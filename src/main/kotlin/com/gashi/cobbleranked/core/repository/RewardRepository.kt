package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.reward.PendingReward
import java.util.UUID

interface RewardRepository {
    suspend fun findPendingRewards(uuid: UUID): List<PendingReward>
    suspend fun addPendingReward(reward: PendingReward): Boolean
    suspend fun markClaimed(rewardId: String): Boolean

    /**
     * Check if a reward has been delivered (record exists in database).
     * Used to prevent duplicate reward delivery on server restarts.
     */
    suspend fun isClaimed(uuid: UUID, rewardId: String): Boolean

    /**
     * Atomically claims a reward if not already claimed.
     * Returns the reward commands if successfully claimed, null if already claimed.
     * This prevents race conditions in concurrent claim attempts.
     */
    suspend fun tryClaimAndGetCommands(rewardId: String): List<String>?
}
