package com.gashi.cobbleranked.feature.restriction

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.RestrictionProfile
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class RestrictionLevel {
    NONE,
    QUEUE,
    READY_CHECK,
    ARENA
}

object RestrictionService {
    private val playerLevels = ConcurrentHashMap<UUID, RestrictionLevel>()

    fun setLevel(playerUuid: UUID, level: RestrictionLevel) {
        if (level == RestrictionLevel.NONE) {
            playerLevels.remove(playerUuid)
        } else {
            playerLevels[playerUuid] = level
        }
    }

    fun getLevel(playerUuid: UUID): RestrictionLevel =
        playerLevels[playerUuid] ?: RestrictionLevel.NONE

    fun clear(playerUuid: UUID) = playerLevels.remove(playerUuid)

    fun clearAll() = playerLevels.clear()

    fun isRestricted(playerUuid: UUID): Boolean = getLevel(playerUuid) != RestrictionLevel.NONE

    private fun getProfile(uuid: UUID): RestrictionProfile? {
        val config = ServiceLocator.config.restrictions
        return when (getLevel(uuid)) {
            RestrictionLevel.QUEUE -> config.queue
            RestrictionLevel.READY_CHECK -> config.arena
            RestrictionLevel.ARENA -> config.arena
            RestrictionLevel.NONE -> null
        }
    }

    fun shouldBlockItemUse(uuid: UUID) = getProfile(uuid)?.blockItemUse ?: false
    fun shouldBlockItemDrop(uuid: UUID) = getProfile(uuid)?.blockItemDrop ?: false
    fun shouldBlockItemPickup(uuid: UUID) = getProfile(uuid)?.blockItemPickup ?: false
    fun shouldBlockEquipmentChange(uuid: UUID) = getProfile(uuid)?.blockEquipmentChange ?: false

    fun shouldBlockBlockBreak(uuid: UUID) = getProfile(uuid)?.blockBlockBreak ?: false
    fun shouldBlockBlockPlace(uuid: UUID) = getProfile(uuid)?.blockBlockPlace ?: false
    fun shouldBlockBlockInteract(uuid: UUID) = getProfile(uuid)?.blockBlockInteract ?: false
    fun shouldBlockContainerAccess(uuid: UUID) = getProfile(uuid)?.blockContainerAccess ?: false
    fun shouldBlockWorkstationAccess(uuid: UUID) = getProfile(uuid)?.blockWorkstationAccess ?: false

    fun shouldBlockEntityInteract(uuid: UUID) = getProfile(uuid)?.blockEntityInteract ?: false
    fun shouldBlockEntityDamage(uuid: UUID) = getProfile(uuid)?.blockEntityDamage ?: false
    fun shouldBlockEntityMount(uuid: UUID) = getProfile(uuid)?.blockEntityMount ?: false

    fun shouldBlockPvp(uuid: UUID) = getProfile(uuid)?.blockPvp ?: false
    fun shouldBlockPve(uuid: UUID) = getProfile(uuid)?.blockPve ?: false
    fun shouldBlockProjectileLaunch(uuid: UUID) = getProfile(uuid)?.blockProjectileLaunch ?: false

    fun shouldBlockTeleport(uuid: UUID) = getProfile(uuid)?.blockTeleport ?: false
    fun shouldBlockPortalUse(uuid: UUID) = getProfile(uuid)?.blockPortalUse ?: false
    fun shouldBlockFlight(uuid: UUID) = getProfile(uuid)?.blockFlight ?: false

    fun shouldBlockPcAccess(uuid: UUID) = getProfile(uuid)?.blockPcAccess ?: false
    fun shouldBlockMoveSwap(uuid: UUID) = getProfile(uuid)?.blockMoveSwap ?: false
    fun isCommandBlocked(uuid: UUID, command: String) = getProfile(uuid)?.isCommandBlocked(command) ?: false

    fun checkBlocked(player: ServerPlayerEntity, check: (UUID) -> Boolean, messageKey: String): Boolean {
        if (check(player.uuid)) {
            return true
        }
        return false
    }
}
