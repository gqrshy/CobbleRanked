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
 *   then) and stashes its facts with [MatchTelemetry.stashFacts] before calling endMatch;
 * - any other close on the server thread: read now from BattleRegistry;
 * - a close from a timer thread: the snapshot is marked needsFacts and BattleCoordinator asks for the read
 *   at once ([MatchTelemetry.prefetch], right where the close is decided, before the verdict and EndHandler):
 *   [completeOnServerThread] runs on the next server task (NULL if the battle is gone by then).
 * The protocol is never copied twice: the end events pass the copy they already made for MatchResult (kept
 * as is up to [MatchTelemetry.MAX_LOG_ENTRIES] entries); only a live battle log is copied here.
 * `had_battle` means "a battle was created" (a battle id is known), independent of what could be read.
 */
object MatchCapture {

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
     * Read [battle] on the server thread. [ownedCopy] = an immutable protocol copy the caller already made and
     * hands over (MatchResult.battleLog): kept by reference when it fits, never copied again.
     */
    fun factsOf(battle: PokemonBattle, ownedCopy: List<String>? = null): BattleFacts? = runCatching {
        val turns = runCatching { battle.turn }.getOrNull()
        val actors = HashMap<UUID, MatchSnapshot.ActorView?>()
        runCatching {
            for (a in battle.actors) {
                val view = actorView(a)
                runCatching { a.getPlayerUUIDs() }.getOrNull()?.forEach { u -> actors[u] = view }
            }
        }
        val owned = ownedCopy?.takeIf { it.isNotEmpty() }
        val (log, cut) = boundedLog(owned, if (owned == null) runCatching { battle.battleLog }.getOrNull() else null)
        BattleFacts(turns, actors, log, cut)
    }.getOrNull()

    /**
     * The protocol to keep: [owned] (immutable, ours) by reference when it fits; else a copy of the newest
     * MAX_LOG_ENTRIES entries of [owned] or of the [live] list. Cut = the start was dropped (its sha256 is then
     * unknown, see TelemetryStore.pack).
     */
    internal fun boundedLog(owned: List<String>?, live: List<String>?): Pair<List<String>?, Boolean> {
        val max = MatchTelemetry.MAX_LOG_ENTRIES
        if (owned != null) {
            return if (owned.size <= max) owned to false
            else runCatching { ArrayList(owned.subList(owned.size - max, owned.size)) as List<String> }.getOrNull() to true
        }
        if (live == null) return null to false
        return runCatching {
            val n = live.size
            val cut = n > max
            ArrayList(if (cut) live.subList(n - max, n) else live) as List<String> to cut
        }.getOrDefault(null to false)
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
            team = mons.map { m -> m.effectedPokemon.species.name }
        )
    }.getOrNull()

    fun capture(match: Match, result: MatchResult, battleId: UUID?): MatchSnapshot? = runCatching {
        if (!MatchTelemetry.isCapturing()) return null
        val stashed = MatchTelemetry.takeFacts(match.id.toString())
        val onThread = MatchTelemetry.onServerThread()
        val facts = stashed ?: if (battleId != null && onThread) {
            runCatching { BattleRegistry.getBattle(battleId) }.getOrNull()?.let { factsOf(it, result.battleLog) }
        } else null
        build(match, result.winnerUuids.firstOrNull(), result.loserUuids.firstOrNull(), result.reason.name, battleId, facts,
            needsFacts = battleId != null && facts == null && !onThread, draw = result.draw)
    }.getOrNull()

    /** A match closed before its battle existed (preparation failed or expired): had_battle = 0, no winner. */
    fun captureCancel(match: Match): MatchSnapshot? = runCatching {
        if (!MatchTelemetry.isCapturing()) return null
        build(match, null, null, "CANCEL", null, null, needsFacts = false)
    }.getOrNull()

    /** Runs on the server thread: fill a needsFacts snapshot from the battle if it still exists. */
    fun completeOnServerThread(s: MatchSnapshot): MatchSnapshot = runCatching {
        if (!s.needsFacts) return s
        val test = testBattleReader
        val f = if (test != null) test(s) else s.battleId?.let { id -> runCatching { BattleRegistry.getBattle(UUID.fromString(id)) }.getOrNull() }?.let { factsOf(it) }
        withFactsOrBlank(s, f)
    }.getOrDefault(s.copy(needsFacts = false))

    /** [s] filled with [f], or closed as «facts unknown» (NULL fields) when the battle could not be read. */
    internal fun withFactsOrBlank(s: MatchSnapshot, f: BattleFacts?): MatchSnapshot =
        if (f == null) s.copy(needsFacts = false) else MatchSnapshot.withFacts(s, f.turns, { u -> f.actors[u] }, f.log, f.logCut)

    private fun build(
        match: Match, winner: UUID?, loser: UUID?, reason: String, battleId: UUID?, facts: BattleFacts?, needsFacts: Boolean,
        draw: Boolean = false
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
            region = { MatchTelemetry.serverName() },
            startedAt = { match.startedAt.toEpochMilli() },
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
