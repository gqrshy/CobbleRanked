package com.gashi.cobbleranked.feature.telemetry

import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.battles.BattleRegistry
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.feature.leaderboard.LeaderboardCache
import java.util.UUID

/**
 * 2.4.0 · Reads a finished match into a [MatchSnapshot] (anti win-trade plan v2, §3.1). Called once from
 * BattleCoordinator.endMatch before anything is torn down (and from cancelMatch for closes without a
 * battle). Never throws into the close; no database access (rank and top-10 ELO come from the
 * leaderboard cache as it is).
 *
 * Battle facts (turns, the actors' alive/HP/team and the protocol copy) are read together, on the SERVER
 * thread only, in one pass:
 * - victory / flee: the Cobblemon event already has the battle (it is no longer in BattleRegistry by
 *   then) and hands endMatch a reader of it; 2.4.3 · endMatch runs that reader only AFTER its idempotency
 *   guard admitted the close, so a duplicate close (a clock already closing it) never reads the battle;
 * - any other close on the server thread: read now from BattleRegistry;
 * - a close from a timer thread: the snapshot is marked needsFacts and BattleCoordinator asks for the read
 *   at once ([MatchTelemetry.prefetch], right where the close is decided, before the verdict and EndHandler):
 *   [completeOnServerThread] runs on the next server task (NULL if the battle is gone by then).
 * 2.4.3 · The protocol telemetry keeps is ONE immutable copy of its own, made here on the server thread
 * (at most [MatchTelemetry.MAX_LOG_ENTRIES] entries): never the MatchResult list that MATCH_ENDED hands to
 * other mods, so nothing they do to it can change what is analysed, packed and hashed.
 * `had_battle` means "a battle was created" (a battle id is known), independent of what could be read.
 * 2.4.4 · Victory and flee copy the protocol ONCE ([ownLog], server thread) and hand telemetry that copy
 * through their reader. 2.4.7 · Only that owned copy is reused: a list an integration passes to the public
 * endMatch is never kept (the battle's live log is copied instead), and MATCH_ENDED subscribers get a mutable
 * copy of their own made off the server thread (2.3.35 behaviour).
 */
object MatchCapture {

    /** 2.4.9 · Battles of tracked matches, kept from their creation (see [HeldBattles]). */
    internal var held = HeldBattles<PokemonBattle>()   // var: tests swap in one with a controlled clock

    /**
     * 2.4.9 · Server thread, the tick the battle is created: keep a reference to it. Never throws.
     * 2.4.10 · Only while telemetry is capturing (nothing reads it otherwise).
     */
    fun hold(battleId: UUID) {
        runCatching {
            if (holdIfCapturing(held, battleId) { BattleRegistry.getBattle(it) }) {
                held.get(battleId)?.let { b -> startTeams.hold(battleId, teamsOf(b)) }
            }
        }
    }

    /**
     * 2.4.17 · Each player's team as brought into the battle, read on the server thread the tick it is created. The
     * row's team is this one: at a close the battle may already be torn down (Cobblemon ends it before
     * BATTLE_VICTORY and GenesisForms reverts megas on BATTLE_ENDED), so an in-battle form is never recorded.
     * Same bookkeeping as [held] (expiry, remove, clear).
     */
    internal var startTeams = HeldBattles<Map<UUID, List<String>>>()

    private fun teamsOf(battle: PokemonBattle): Map<UUID, List<String>> {
        val out = HashMap<UUID, List<String>>()
        runCatching {
            for (a in battle.actors) runCatching {
                val team = a.pokemonList.map { m -> monId(m.effectedPokemon.species.name, m.effectedPokemon.form.name) }
                a.getPlayerUUIDs().forEach { u -> out[u] = team }
            }
        }
        return out
    }

    /** [view] with the team read at battle creation when there is one. */
    internal fun withStartTeam(view: MatchSnapshot.ActorView?, start: List<String>?): MatchSnapshot.ActorView? =
        if (view == null || start == null) view else view.copy(team = start)

    private fun dropHeld(id: UUID?) {
        held.remove(id); startTeams.remove(id)
    }

    /** The gate of [hold], generic so it is testable without Cobblemon. */
    internal fun <T : Any> holdIfCapturing(cache: HeldBattles<T>, battleId: UUID, lookup: (UUID) -> T?): Boolean {
        if (MatchTelemetry.capturingGen() == null) return false
        return lookup(battleId)?.let { cache.hold(battleId, it) } ?: false
    }

    /**
     * 2.4.11 · Telemetry's end_reason for a Cobblemon victory: FORFEIT when Cobblemon closed the battle because a
     * player forfeited from its battle UI (endResult = FORFEIT, set before BATTLE_VICTORY in 1.8.3/1.8.4), else
     * null (the MatchResult's own reason). Read by reflection: the compile jar (1.8.1) has no endResult. Never throws.
     */
    internal fun endReasonOf(result: MatchResult, override: TelemetryEndReason?): String = override?.name ?: result.reason.name

    fun nativeEndReason(battle: Any): TelemetryEndReason? = runCatching {
        val r = battle.javaClass.getMethod("getEndResult").invoke(battle)
        if (r != null && r.toString() == "FORFEIT") TelemetryEndReason.FORFEIT else null
    }.getOrNull()

    /** 2.4.10 · Drop expired references (telemetry worker, once a minute). Never throws. */
    fun sweepHeld() {
        runCatching { held.sweep() }
        runCatching { startTeams.sweep() }
    }

    /** 2.4.10 · Telemetry stopped: drop every reference. Never throws. */
    fun clearHeld() {
        runCatching { held.clear() }
        runCatching { startTeams.clear() }
    }

    /** 2.4.9 · The match closed (any path): the held battle expires shortly. Never throws. */
    fun retire(battleId: UUID?) {
        runCatching { held.retire(battleId) }
        runCatching { startTeams.retire(battleId) }
    }

    /** The battle from the registry, or the held one when Cobblemon already removed it. Server thread only. */
    private fun battleOf(id: UUID): PokemonBattle? =
        runCatching { BattleRegistry.getBattle(id) }.getOrNull() ?: runCatching { held.get(id) }.getOrNull()

    /** Test-only: stands for BattleRegistry + factsOf in [completeOnServerThread] (never set in production code). */
    @Volatile internal var testBattleReader: ((MatchSnapshot) -> BattleFacts?)? = null

    /** Combat facts read in one pass on the server thread. Any field may be null (= unknown). */
    data class BattleFacts(
        val turns: Int?,
        val actors: Map<UUID, MatchSnapshot.ActorView?>,
        val log: List<String>?,
        val logCut: Boolean
    )

    /**
     * 2.4.4 · The one copy of a battle's live protocol made at a victory/flee (server thread): unmodifiable, and
     * its backing list is referenced by nothing else, so no reader can ever change it.
     */
    fun ownLog(live: List<String>): List<String> = java.util.Collections.unmodifiableList(ArrayList(live))

    /** 2.4.14 · Species plus its form unless Normal (as ApiSyncService.formatPokemonSpecies): «ninetales-alola». */
    internal fun monId(species: String, form: String?): String =
        if (form.isNullOrBlank() || form.equals("Normal", ignoreCase = true)) species else "$species-$form"

    /** What a victory or flee close hands to BattleCoordinator.closeMatch. */
    class CloseInputs(val log: List<String>, val reason: TelemetryEndReason?, val facts: (() -> BattleFacts?)?)

    /**
     * 2.4.12-2.4.13 · Shared by the victory and flee closes. Capture off: the plain 2.3.35 copy, no private copy,
     * no reflection, no battle reader. Capture on: one private copy, the native reason ([reason], read now) and a
     * reader over that same copy.
     */
    fun <B> closeInputs(
        capturing: Boolean, live: List<String>, battle: B,
        reason: (B) -> TelemetryEndReason?, facts: (B, List<String>) -> BattleFacts?,
        own: (List<String>) -> List<String> = ::ownLog
    ): CloseInputs {
        if (!capturing) return CloseInputs(live.toList(), null, null)
        val owned = own(live)
        return CloseInputs(owned, reason(battle)) { facts(battle, owned) }
    }

    /**
     * Read [battle] on the server thread. [source] = the [ownLog] copy the caller already made (reused as is,
     * only bounded to its newest MAX_LOG_ENTRIES). Null = copy the battle's live log.
     */
    fun factsOf(battle: PokemonBattle, owned: List<String>? = null): BattleFacts? = runCatching {
        val turns = runCatching { battle.turn }.getOrNull()
        val actors = HashMap<UUID, MatchSnapshot.ActorView?>()
        val start = runCatching { startTeams.get(battle.battleId) }.getOrNull()
        runCatching {
            for (a in battle.actors) {
                val view = actorView(a)
                runCatching { a.getPlayerUUIDs() }.getOrNull()?.forEach { u -> actors[u] = withStartTeam(view, start?.get(u)) }
            }
        }
        val (log, cut) = if (!owned.isNullOrEmpty()) boundedOwned(owned) else boundedLog(runCatching { battle.battleLog }.getOrNull())
        BattleFacts(turns, actors, log, cut)
    }.getOrNull()

    /**
     * The protocol to keep: an unmodifiable copy of the newest MAX_LOG_ENTRIES entries of [src], ours alone.
     * Cut = the start was dropped (its sha256 is then unknown, see TelemetryStore.pack).
     */
    internal fun boundedLog(src: List<String>?): Pair<List<String>?, Boolean> {
        if (src == null) return null to false
        val max = MatchTelemetry.MAX_LOG_ENTRIES
        return runCatching {
            val n = src.size
            val cut = n > max
            java.util.Collections.unmodifiableList(ArrayList(if (cut) src.subList(n - max, n) else src)) as List<String> to cut
        }.getOrDefault(null to false)
    }

    /** [owned] = an [ownLog] list: kept by reference, or an unmodifiable view of its newest entries (no copy). */
    internal fun boundedOwned(owned: List<String>): Pair<List<String>, Boolean> {
        val max = MatchTelemetry.MAX_LOG_ENTRIES
        val n = owned.size
        return if (n > max) java.util.Collections.unmodifiableList(owned.subList(n - max, n)) to true else owned to false
    }

    /** All of one side read together; any failing read blanks the whole view (never a fake 0). */
    private fun actorView(actor: com.cobblemon.mod.common.api.battles.model.actor.BattleActor): MatchSnapshot.ActorView? = runCatching {
        val mons = actor.pokemonList.toList()
        val hp = mons.map { it.health to it.maxHealth }
        val max = hp.sumOf { it.second }
        val cur = hp.sumOf { it.first.coerceAtLeast(0) }
        MatchSnapshot.ActorView(
            alive = hp.count { it.first > 0 },
            teamSize = mons.size,
            hpPct = if (max > 0) (cur * 100 / max) else null,
            team = mons.map { m -> monId(m.effectedPokemon.species.name, m.effectedPokemon.form.name) }
        )
    }.getOrNull()

    /**
     * [facts] = reader of the battle the caller still holds (Cobblemon victory/flee events, server thread), run
     * here, i.e. only once endMatch admitted the close. On the server thread without it: BattleRegistry.
     */
    fun capture(
        match: Match, result: MatchResult, battleId: UUID?, battleStartedAt: Long? = null, facts: (() -> BattleFacts?)? = null,
        draw: Boolean = false, reason: TelemetryEndReason? = null
    ): MatchSnapshot? = runCatching {
        // 2.4.4 · The telemetry start is fixed BEFORE anything is read: the snapshot carries it, and admit only
        // accepts it while that same start is running.
        val gen = MatchTelemetry.capturingGen() ?: return null
        val onThread = MatchTelemetry.onServerThread()
        val facts = if (!onThread) null else (facts?.let { f -> runCatching(f).getOrNull() } ?: battleId?.let { id ->
            battleOf(id)?.let { factsOf(it) }
        })
        // 2.4.10 · Read on the server thread (or nothing left to read): the held reference is no longer needed.
        if (onThread) dropHeld(battleId)
        // 2.4.11 · [reason] = telemetry's own end_reason when it differs from the game's (native forfeit, AFK).
        build(match, result.winnerUuids.firstOrNull(), result.loserUuids.firstOrNull(), endReasonOf(result, reason), battleId, facts,
            needsFacts = battleId != null && facts == null && !onThread, draw = draw, battleStartedAt = battleStartedAt,
            region = MatchTelemetry.serverIdOf(gen))?.copy(gen = gen)
    }.getOrNull()

    /**
     * A match cancelled without a result. No battle: had_battle = 0. 2.4.4 · [battleId] = a battle that WAS
     * created (e.g. the pending-match timeout fired during the start music): had_battle = 1 and its facts are
     * read like any other close (now on the server thread, else deferred: the caller prefetches).
     */
    fun captureCancel(match: Match, battleId: UUID? = null, battleStartedAt: Long? = null, reason: String = "CANCEL"): MatchSnapshot? = runCatching {
        val gen = MatchTelemetry.capturingGen() ?: return null
        val onThread = MatchTelemetry.onServerThread()
        val facts = if (battleId == null || !onThread) null
            else battleOf(battleId)?.let { factsOf(it) }
        if (onThread) dropHeld(battleId)
        build(match, null, null, reason, battleId, facts, needsFacts = battleId != null && facts == null && !onThread,
            battleStartedAt = battleStartedAt, region = MatchTelemetry.serverIdOf(gen))?.copy(gen = gen)
    }.getOrNull()

    /** Runs on the server thread: fill a needsFacts snapshot from the battle if it still exists. */
    fun completeOnServerThread(s: MatchSnapshot): MatchSnapshot = runCatching {
        if (!s.needsFacts) return s
        val test = testBattleReader
        val id = s.battleId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val f = if (test != null) test(s) else id?.let { battleOf(it) }?.let { factsOf(it) }
        runCatching { dropHeld(id) }
        withFactsOrBlank(s, f)
    }.getOrDefault(s.copy(needsFacts = false))

    /** [s] filled with [f], or closed as «facts unknown» (NULL fields) when the battle could not be read. */
    internal fun withFactsOrBlank(s: MatchSnapshot, f: BattleFacts?): MatchSnapshot =
        if (f == null) s.copy(needsFacts = false) else MatchSnapshot.withFacts(s, f.turns, { u -> f.actors[u] }, f.log, f.logCut)

    private fun build(
        match: Match, winner: UUID?, loser: UUID?, reason: String, battleId: UUID?, facts: BattleFacts?, needsFacts: Boolean,
        draw: Boolean = false, battleStartedAt: Long? = null, region: String
    ): MatchSnapshot? {
        val top = runCatching { LeaderboardCache.peek(match.format) }.getOrNull()
        return MatchSnapshot.build(
            matchId = match.id,
            players = match.players.map { it.uuid },
            winner = winner,
            loser = loser,
            endReason = reason,
            endedAt = System.currentTimeMillis(),
            battleId = { battleId },
            seasonStarted = { match.seasonName },
            format = { match.format.name },
            type = { match.type.name },
            region = { region },
            startedAt = { battleStartedAt },
            matchedAt = { match.startedAt.toEpochMilli() },
            // The scheduled end of the season the match STARTED in, from the season schedule (its own date,
            // time and zone), never the season running at close nor the JVM zone.
            seasonEndScheduled = { ServiceLocator.seasonManager?.scheduledEndMillis(match.seasonName) },
            turns = { facts?.turns },
            actor = { uuid -> facts?.actors?.get(uuid) },
            rank = { uuid -> top?.indexOfFirst { it.uuid == uuid }?.takeIf { it >= 0 }?.plus(1) },
            elo = { uuid -> top?.firstOrNull { it.uuid == uuid }?.elo },
            top10Elo = { top?.getOrNull(9)?.elo },
            battleLog = { facts?.log },
            logCut = facts?.logCut == true,
            needsFacts = needsFacts,
            draw = draw
        )
    }
}
