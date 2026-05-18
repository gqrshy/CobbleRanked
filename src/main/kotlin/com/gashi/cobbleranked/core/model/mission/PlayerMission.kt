package com.gashi.cobbleranked.core.model.mission

import java.time.Instant
import java.util.UUID

/**
 * Player's progress on a mission
 */
data class PlayerMission(
    val uuid: UUID,
    val missionId: String,
    val progress: Int,
    val completed: Boolean,
    val claimed: Boolean = false,
    val currentStreak: Int = 0,
    val lastResetAt: Instant
)

/**
 * Claimed milestone tracking
 */
data class ClaimedMilestone(
    val uuid: UUID,
    val milestoneId: String,
    val claimedAt: Instant = Instant.now()
)
