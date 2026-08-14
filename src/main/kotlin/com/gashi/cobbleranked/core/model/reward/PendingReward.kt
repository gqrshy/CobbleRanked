package com.gashi.cobbleranked.core.model.reward

import java.util.UUID

data class PendingReward(
    val id: String,
    val uuid: UUID,
    val seasonName: String,
    val rewardType: String,
    val commands: List<String>,
    val claimed: Boolean = false,
    val executed: Boolean = false
)
