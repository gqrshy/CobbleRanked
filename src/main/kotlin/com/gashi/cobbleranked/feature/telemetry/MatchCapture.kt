package com.gashi.cobbleranked.feature.telemetry

import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.battles.BattleRegistry
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.feature.leaderboard.LeaderboardCache
import java.time.ZoneId
import java.util.UUID

/**
 * 2.4.0 · Reads a finished match into a [MatchSnapshot] (anti win-trade plan v2, §3.1). Called once from
 * BattleCoordinator.endMatch before anything is torn down. Every read is a separate lambda that
 * [MatchSnapshot.build] runs inside its own runCatching; the whole call is wrapped again, so this can
 * only ever return null, never throw into the match close. No database access here: rank and top-10 ELO
 * come from the leaderboard cache as it is.
 */
object MatchCapture {

    fun capture(match: Match, result: MatchResult, battleId: UUID?): MatchSnapshot? = runCatching {
        val battle: PokemonBattle? = battleId?.let { runCatching { BattleRegistry.getBattle(it) }.getOrNull() }
        val top = runCatching { LeaderboardCache.peek(match.format) }.getOrNull()
        MatchSnapshot.build(
            matchId = match.id,
            players = match.players.map { it.uuid },
            winner = result.winnerUuids.firstOrNull(),
            loser = result.loserUuids.firstOrNull(),
            endReason = result.reason.name,
            endedAt = System.currentTimeMillis(),
            battleId = { battleId?.takeIf { battle != null } },
            seasonStarted = { match.seasonName },
            format = { match.format.name },
            type = { match.type.name },
            region = { MatchTelemetry.serverName() },
            startedAt = { match.startedAt.toEpochMilli() },
            seasonEndScheduled = {
                ServiceLocator.seasonManager?.currentSeason?.endDate?.plusDays(1)
                    ?.atStartOfDay(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
            },
            turns = { battle?.turn },
            actor = { uuid -> actorView(battle, uuid) },
            rank = { uuid -> top?.indexOfFirst { it.uuid == uuid }?.takeIf { it >= 0 }?.plus(1) },
            elo = { uuid -> top?.firstOrNull { it.uuid == uuid }?.elo },
            top10Elo = { top?.getOrNull(9)?.elo },
            battleLog = { battle?.battleLog }
        )
    }.getOrNull()

    private fun actorView(battle: PokemonBattle?, uuid: UUID): MatchSnapshot.ActorView? {
        val actor = battle?.actors?.firstOrNull { a -> a.getPlayerUUIDs().any { it == uuid } } ?: return null
        val mons = actor.pokemonList
        val max = mons.sumOf { runCatching { it.maxHealth }.getOrDefault(0) }
        val cur = mons.sumOf { runCatching { it.health }.getOrDefault(0).coerceAtLeast(0) }
        return MatchSnapshot.ActorView(
            alive = mons.count { runCatching { it.health > 0 }.getOrDefault(false) },
            teamSize = mons.size,
            hpPct = if (max > 0) (cur * 100 / max) else null,
            team = mons.map { m -> runCatching { m.effectedPokemon.species.name }.getOrDefault("?") }
        )
    }
}
