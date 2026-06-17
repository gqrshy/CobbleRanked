package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.reward.PendingReward
import java.util.UUID

interface RewardRepository {
    suspend fun findPendingRewards(uuid: UUID): List<PendingReward>
    suspend fun addPendingReward(reward: PendingReward): Boolean
    suspend fun markClaimed(rewardId: String): Boolean

    /**
     * Check if a reward record exists (regardless of claimed flag).
     * Kept for legacy callers; new code should prefer [wasDelivered] when the intent is
     * "skip because the player already received this reward".
     */
    suspend fun isClaimed(uuid: UUID, rewardId: String): Boolean

    /**
     * Check if a reward was actually delivered to the player (`claimed = TRUE`).
     * Use this for re-delivery dedupe so that a previously-queued-but-unclaimed reward
     * can still be replaced/upserted with up-to-date commands.
     */
    suspend fun wasDelivered(uuid: UUID, rewardId: String): Boolean

    /**
     * Atomically claims a reward if not already claimed.
     * Returns the reward commands if successfully claimed, null if already claimed.
     * This prevents race conditions in concurrent claim attempts.
     */
    suspend fun tryClaimAndGetCommands(rewardId: String): List<String>?

    /**
     * Delete all pending_rewards rows for a player (both claimed and unclaimed).
     * Intended for admin recovery after schema/format migrations. Returns rows deleted.
     */
    suspend fun deleteAllForPlayer(uuid: UUID): Int

    /**
     * Sweep pending_rewards rows older than [maxAgeMillis] that are still unclaimed.
     * Returns the number of rows purged. Used by the 30-day expiration task.
     */
    suspend fun deleteExpired(maxAgeMillis: Long): Int
}
