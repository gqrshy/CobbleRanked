package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import java.util.UUID

interface FormatStatsRepository {
    suspend fun find(uuid: UUID, format: BattleFormat, seasonName: String): FormatStats?
    suspend fun save(stats: FormatStats)
    suspend fun findAllByPlayer(uuid: UUID, seasonName: String): List<FormatStats>
    suspend fun findTopByFormat(format: BattleFormat, seasonName: String, limit: Int): List<FormatStats>
    suspend fun getRank(uuid: UUID, format: BattleFormat, seasonName: String): Int
    suspend fun findAllBySeason(seasonName: String): List<FormatStats>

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
