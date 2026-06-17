package com.gashi.cobbleranked.integration.permission

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.api.event.CobbleRankedEvents
import com.gashi.cobbleranked.core.model.player.RankTier
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Listener for rank changes, updates LuckPerms permissions accordingly.
 */
object RankChangeListener {
    private val logger = LoggerFactory.getLogger(RankChangeListener::class.java)

    fun register() {
        CobbleRankedEvents.RANK_CHANGED.register { uuid, oldTier, newTier ->
            onRankChanged(uuid, oldTier, newTier)
        }
        logger.info("RankChangeListener registered")
    }

    private fun onRankChanged(uuid: UUID, oldTier: RankTier, newTier: RankTier) {
        val permissionService = ServiceLocator.permissionService

        // Check if LuckPerms integration is enabled
        if (!permissionService.isAvailable) {
            logger.debug("LuckPerms not available, skipping rank permission update for $uuid")
            return
        }

        // Update permissions asynchronously using ServiceLocator's coroutine scope
        ServiceLocator.modScope.launch {
            try {
                // ordinal == 0 is the starting tier (whatever its name) — no previous LuckPerms group to remove.
                val oldKey = if (oldTier.ordinal == 0) null else oldTier.name
                val newKey = newTier.name

                permissionService.updateRankPermissions(uuid, oldKey, newKey)
                logger.debug("Updated LuckPerms permissions for $uuid: $oldKey -> $newKey")
            } catch (e: Exception) {
                logger.error("Failed to update LuckPerms permissions for $uuid: ${e.message}")
            }
        }
    }
}
