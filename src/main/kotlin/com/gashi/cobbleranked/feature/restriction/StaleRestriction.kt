package com.gashi.cobbleranked.feature.restriction

import com.gashi.cobbleranked.ServiceLocator
import java.util.UUID

/**
 * One rule for «this restriction leaked»: the player is restricted but in no queue and no match (same as 2.4.18).
 * 2.4.24 · A host waiting for its cross-region rival is cleared again when it opens a menu: keeping READY_CHECK
 * there made the mailbox lose reward items (ItemDropMixin cancels /give's overflow drop). PvpGuard does not need
 * the level: it also counts GlobalQueueService.isBusy as «in ranked».
 */
object StaleRestriction {
    fun isStale(
        uuid: UUID,
        inQueue: (UUID) -> Boolean = { ServiceLocator.queueManager.isInQueue(it) },
        inMatch: (UUID) -> Boolean = { ServiceLocator.battleCoordinator.isInMatch(it) },
    ): Boolean = !inQueue(uuid) && !inMatch(uuid)

    /** Clears [uuid]'s restriction when it leaked; true if it did. */
    fun clearIfStale(uuid: UUID): Boolean {
        if (!RestrictionService.isRestricted(uuid) || !isStale(uuid)) return false
        RestrictionService.clear(uuid)
        return true
    }
}
