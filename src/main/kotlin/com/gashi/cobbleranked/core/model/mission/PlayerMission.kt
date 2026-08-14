package com.gashi.cobbleranked.core.model.mission

import java.time.Instant
import java.util.UUID

data class PlayerMission(
    val uuid: UUID,
    val missionId: String,
    val progress: Int,
    val completed: Boolean,
    val claimed: Boolean = false,
    val currentStreak: Int = 0,
    val lastResetAt: Instant
)

data class ClaimedMilestone(
    val uuid: UUID,
    val milestoneId: String,
    val claimedAt: Instant = Instant.now()
)
