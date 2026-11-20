package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import java.util.UUID

interface FormatStatsRepository {
    suspend fun find(uuid: UUID, format: BattleFormat, seasonName: String): FormatStats?
    suspend fun save(stats: FormatStats)
    suspend fun findAllByPlayer(uuid: UUID, seasonName: String): List<FormatStats>
    suspend fun findTopByFormat(format: BattleFormat, seasonName: String, limit: Int): List<FormatStats>

    /**
     * Season-reward leaderboard: like [findTopByFormat] but only players who played at least
     * [minMatches] matches, won [minWins] and faced [minOpponents] different opponents in this format
     * and season (Felix 20-10). Ranks are counted among the eligible players only.
     * The default (non-SQL backends) cannot count opponents and only checks matches and wins.
     */
    suspend fun findTopEligibleByFormat(
        format: BattleFormat,
        seasonName: String,
        limit: Int,
        minMatches: Int,
        minWins: Int,
        minOpponents: Int
    ): List<FormatStats> =
        findTopByFormat(format, seasonName, Int.MAX_VALUE)
            .filter { it.matches >= minMatches && it.wins >= minWins }
            .take(limit)
    suspend fun getRank(uuid: UUID, format: BattleFormat, seasonName: String): Int
    suspend fun findAllBySeason(seasonName: String): List<FormatStats>

    /**
     * +1 flee_count in one atomic write, creating the row with default stats if the player had none
     * for this format and season. Never touches ELO, wins or any other column of an existing row.
     */
    suspend fun incrementFleeCount(uuid: UUID, format: BattleFormat, seasonName: String)

    /**
     * Decrement flee_count for all players in a season by [decayRate].
     * Values are clamped to 0 (never go negative).
     */
    suspend fun decrementFleeCounts(seasonName: String, decayRate: Int)

    /**
     * Decay ELO for inactive players above [minimumElo].
     * Players whose last match was more than [thresholdMs] ago lose [decayPerDay] ELO
     * per full day of inactivity beyond the threshold.
     * ELO is never reduced below [floorElo].
     * @return List of (uuid, format, eloBefore, eloAfter) for players who were decayed.
     */
    suspend fun decayInactiveElo(
        seasonName: String,
        thresholdMs: Long,
        minimumElo: Int,
        decayPerDay: Int,
        floorElo: Int
    ): List<DecayedEntry>
}

data class DecayedEntry(
    val uuid: UUID,
    val format: BattleFormat,
    val eloBefore: Int,
    val eloAfter: Int
)
