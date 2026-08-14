package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.reward.PendingReward
import java.util.UUID

interface RewardRepository {
    suspend fun findPendingRewards(uuid: UUID): List<PendingReward>
    suspend fun addPendingReward(reward: PendingReward): Boolean

    suspend fun tryInsertPending(reward: PendingReward): Boolean
    suspend fun markClaimed(rewardId: String): Boolean

    suspend fun isClaimed(uuid: UUID, rewardId: String): Boolean

    suspend fun tryClaimAndGetCommands(rewardId: String): List<String>?

    suspend fun findClaimedNotExecuted(uuid: UUID): List<PendingReward>

    suspend fun markExecuted(rewardId: String): Boolean

    // Atomic FALSE->TRUE transition; returns commands only for the single winning caller (prevents double payout).
    suspend fun tryMarkExecutedAndGetCommands(rewardId: String): List<String>?
}
