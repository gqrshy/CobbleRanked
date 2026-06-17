package com.gashi.cobbleranked.core.model.reward

import java.util.UUID

/**
 * Single row in the `pending_rewards` table.
 *
 * @property createdAt Unix millis when the row was inserted. Used by the 30-day expiration
 *                    sweeper to delete stale unclaimed rewards. `0` for legacy rows that
 *                    were created before the column existed; the migration backfills these
 *                    to "now" so they get a fresh expiry window instead of being purged.
 */
data class PendingReward(
    val id: String,
    val uuid: UUID,
    val seasonName: String,
    val rewardType: String,
    val commands: List<String>,
    val claimed: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)
