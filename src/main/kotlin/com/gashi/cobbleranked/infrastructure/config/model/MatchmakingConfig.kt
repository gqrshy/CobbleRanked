package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class MatchmakingConfig(
    val recentOpponentAvoidance: RecentOpponentAvoidanceConfig = RecentOpponentAvoidanceConfig()
)

@Serializable
data class RecentOpponentAvoidanceConfig(
    val enabled: Boolean = true,
    val avoidCount: Int = 3,
    val expirationSeconds: Int = 300,
    val relaxAfterSeconds: Int = 120,
    val minimumQueueSize: Int = 4
)
