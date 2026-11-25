package com.gashi.cobbleranked.feature.restriction

import com.gashi.cobbleranked.ServiceLocator
import java.util.UUID

/**
 * 2.4.20 · One rule for «this restriction leaked»: the player is restricted but in no queue, no match and no
 * cross-region match waiting for its rival (GlobalQueueService.isBusy). The menus and the join cleanup used to
 * skip the last check and cleared the READY_CHECK of a host waiting for its rival, which also lifted PvpGuard.
 */
object StaleRestriction {
    fun isStale(
        uuid: UUID,
        inQueue: (UUID) -> Boolean = { ServiceLocator.queueManager.isInQueue(it) },
        inMatch: (UUID) -> Boolean = { ServiceLocator.battleCoordinator.isInMatch(it) },
        crossRegionPending: (UUID) -> Boolean = { ServiceLocator.globalQueue?.isBusy(it) == true },
    ): Boolean = !inQueue(uuid) && !inMatch(uuid) && !crossRegionPending(uuid)

    /** Clears [uuid]'s restriction when it leaked; true if it did. */
    fun clearIfStale(uuid: UUID): Boolean {
        if (!RestrictionService.isRestricted(uuid) || !isStale(uuid)) return false
        RestrictionService.clear(uuid)
        return true
    }
}
