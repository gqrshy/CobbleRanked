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
 * - a close from a timer thread: the snapshot is marked needsFacts and [completeOnServerThread] reads
 *   them on the server thread when it is queued (NULL if the battle is gone by then).
 * `had_battle` means "a battle was created" (a battle id is known), independent of what could be read.
 */
object MatchCapture {

    /** Combat facts read in one pass on the server thread. Any field may be null (= unknown). */
    data class BattleFacts(
        val turns: Int?,
        val actors: Map<UUID, MatchSnapshot.ActorView?>,
        val log: List<String>?,
        val logCut: Boolean
    )

    /** Read [battle] on the server thread. [logCopy] = a protocol copy the caller already made. */
    fun factsOf(battle: PokemonBattle, logCopy: List<String>? = null): BattleFacts? = runCatching {
        val turns = runCatching { battle.turn }.getOrNull()
        val actors = HashMap<UUID, MatchSnapshot.ActorView?>()
        runCatching {
            for (a in battle.actors) {
                val view = actorView(a)
                runCatching { a.getPlayerUUIDs() }.getOrNull()?.forEach { u -> actors[u] = view }
            }
        }
        val src = logCopy ?: runCatching { battle.battleLog }.getOrNull()
        val cut = src != null && src.size > MatchTelemetry.MAX_LOG_ENTRIES
        val log = src?.let { l -> runCatching { (if (cut) l.subList(l.size - MatchTelemetry.MAX_LOG_ENTRIES, l.size) else l).toList() }.getOrNull() }
        BattleFacts(turns, actors, log, cut)
    }.getOrNull()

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
        val server = ServiceLocator.server
        val onThread = server == null || server.isOnThread
        val facts = stashed ?: if (battleId != null && onThread) {
            runCatching { BattleRegistry.getBattle(battleId) }.getOrNull()?.let { factsOf(it, result.battleLog.takeIf { l -> l.isNotEmpty() }) }
        } else null
        build(match, result.winnerUuids.firstOrNull(), result.loserUuids.firstOrNull(), result.reason.name, battleId, facts,
            needsFacts = battleId != null && facts == null && !onThread)
    }.getOrNull()

    /** A match closed before its battle existed (preparation failed or expired): had_battle = 0, no winner. */
    fun captureCancel(match: Match): MatchSnapshot? = runCatching {
        if (!MatchTelemetry.isCapturing()) return null
        build(match, null, null, "CANCEL", null, null, needsFacts = false)
    }.getOrNull()

    /** Runs on the server thread: fill a needsFacts snapshot from the battle if it still exists. */
    fun completeOnServerThread(s: MatchSnapshot): MatchSnapshot = runCatching {
        if (!s.needsFacts) return s
        val f = s.battleId?.let { id -> runCatching { BattleRegistry.getBattle(UUID.fromString(id)) }.getOrNull() }?.let { factsOf(it) }
            ?: return s.copy(needsFacts = false)
        MatchSnapshot.withFacts(s, f.turns, { u -> f.actors[u] }, f.log, f.logCut)
    }.getOrDefault(s.copy(needsFacts = false))

    private fun build(
        match: Match, winner: UUID?, loser: UUID?, reason: String, battleId: UUID?, facts: BattleFacts?, needsFacts: Boolean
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
            needsFacts = needsFacts
        )
    }
}
