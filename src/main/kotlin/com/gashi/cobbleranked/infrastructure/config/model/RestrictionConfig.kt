package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class RestrictionConfig(
    val queue: RestrictionProfile = RestrictionProfile.queue(),
    val arena: RestrictionProfile = RestrictionProfile.arena()
)

@Serializable
data class RestrictionProfile(
    val blockItemUse: Boolean = false,
    val blockItemDrop: Boolean = false,
    val blockItemPickup: Boolean = false,
    val blockEquipmentChange: Boolean = false,
    val blockBlockBreak: Boolean = false,
    val blockBlockPlace: Boolean = false,
    val blockBlockInteract: Boolean = false,
    val blockContainerAccess: Boolean = false,
    val blockWorkstationAccess: Boolean = false,
    val blockEntityInteract: Boolean = false,
    val blockEntityDamage: Boolean = false,
    val blockEntityMount: Boolean = false,
    val blockPvp: Boolean = false,
    val blockPve: Boolean = false,
    val blockProjectileLaunch: Boolean = false,
    val blockTeleport: Boolean = false,
    val blockPortalUse: Boolean = false,
    val blockFlight: Boolean = false,
    val blockPcAccess: Boolean = false,
    val blockMoveSwap: Boolean = false,
    val blockedCommands: List<String> = emptyList()
) {
    fun isCommandBlocked(command: String): Boolean {
        if (blockedCommands.isEmpty()) return false
        val rootCommand = command.trimStart('/').split(" ").firstOrNull()?.lowercase() ?: return false
        return blockedCommands.any { it.lowercase() == rootCommand }
    }

    companion object {
        fun queue() = RestrictionProfile(
            blockEquipmentChange = true,
            blockTeleport = true,
            blockPortalUse = true,
            blockPcAccess = true,
            blockMoveSwap = true,
            blockedCommands = listOf("tp", "teleport", "spawn", "home", "warp", "tpa", "pc", "pokeheal")
        )

        fun arena() = RestrictionProfile(
            blockItemUse = true,
            blockItemDrop = true,
            blockItemPickup = true,
            blockEquipmentChange = true,
            blockBlockBreak = true,
            blockBlockPlace = true,
            blockBlockInteract = true,
            blockContainerAccess = true,
            blockWorkstationAccess = true,
            blockEntityInteract = true,
            blockEntityDamage = true,
            blockEntityMount = true,
            blockPvp = true,
            blockPve = true,
            blockProjectileLaunch = true,
            blockTeleport = true,
            blockPortalUse = true,
            blockFlight = true,
            blockPcAccess = true,
            blockMoveSwap = true,
            blockedCommands = listOf("tp", "teleport", "spawn", "home", "warp", "tpa", "pc", "pokeheal", "heal", "feed", "fly", "gamemode", "gm", "ranked", "casual")
        )
    }
}
