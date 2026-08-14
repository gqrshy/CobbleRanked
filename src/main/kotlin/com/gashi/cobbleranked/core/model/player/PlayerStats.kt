package com.gashi.cobbleranked.core.model.player

import java.time.Instant
import java.util.UUID

data class PlayerStats(
    val uuid: UUID,
    val totalMatches: Int = 0,
    val totalWins: Int = 0,
    val lastPlayedAt: Instant? = null
) {
    val winRate: Double
        get() = if (totalMatches > 0) totalWins.toDouble() / totalMatches else 0.0
}
