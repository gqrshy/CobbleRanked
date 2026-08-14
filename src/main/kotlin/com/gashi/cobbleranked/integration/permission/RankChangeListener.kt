package com.gashi.cobbleranked.integration.permission

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.api.event.CobbleRankedEvents
import com.gashi.cobbleranked.core.model.player.RankTier
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.UUID

object RankChangeListener {
    private val logger = LoggerFactory.getLogger(RankChangeListener::class.java)

    fun register() {
        CobbleRankedEvents.RANK_CHANGED.register { uuid, oldTier, newTier, _ ->
            onRankChanged(uuid, oldTier, newTier)
        }
        logger.info("RankChangeListener registered")
    }

    private fun onRankChanged(uuid: UUID, oldTier: RankTier, newTier: RankTier) {
        val permissionService = ServiceLocator.permissionService

        if (!permissionService.isAvailable) {
            logger.debug("LuckPerms not available, skipping rank permission update for $uuid")
            return
        }

        ServiceLocator.modScope.launch {
            try {
                val oldKey = if (oldTier == RankTier.POKEBALL) null else oldTier.name
                val newKey = newTier.name

                permissionService.updateRankPermissions(uuid, oldKey, newKey)
                logger.debug("Updated LuckPerms permissions for $uuid: $oldKey -> $newKey")
            } catch (e: Exception) {
                logger.error("Failed to update LuckPerms permissions for $uuid: ${e.message}")
            }
        }
    }
}
