package com.gashi.cobbleranked.feature.arena

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import net.minecraft.registry.RegistryKey
import net.minecraft.registry.RegistryKeys
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.Identifier
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object PositionService {
    private val positions = ConcurrentHashMap<UUID, SavedPosition>()
    private const val TTL_MS = 3600_000L

    data class SavedPosition(
        val x: Double,
        val y: Double,
        val z: Double,
        val yaw: Float,
        val pitch: Float,
        val worldId: String,
        val timestamp: Long = System.currentTimeMillis()
    )

    fun save(player: ServerPlayerEntity) {
        positions[player.uuid] = SavedPosition(
            x = player.x,
            y = player.y,
            z = player.z,
            yaw = player.yaw,
            pitch = player.pitch,
            worldId = player.world.registryKey.value.toString()
        )
    }

    fun returnToExitOrOrigin(player: ServerPlayerEntity, arena: com.gashi.cobbleranked.core.model.arena.Arena): Boolean {
        val exitPos = arena.exitPos
        if (exitPos != null) {
            val server = ServiceLocator.server ?: return false
            val exitWorldId = arena.exitWorld ?: arena.world
            val worldKey = RegistryKey.of(RegistryKeys.WORLD, exitWorldId)
            val world = server.getWorld(worldKey) ?: return restore(player)
            CobbleRankedMod.logger.info("[PositionService] Returning ${player.uuid} to arena exit $exitWorldId")
            server.execute {
                try {
                    player.teleport(world, exitPos.x, exitPos.y, exitPos.z, setOf(), exitPos.yaw, exitPos.pitch)
                    clear(player.uuid)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("Failed to teleport player ${player.uuid} to arena exit: ${e.message}", e)
                }
            }
            return true
        }
        return restore(player)
    }

    fun restore(player: ServerPlayerEntity): Boolean {
        val pos = positions[player.uuid] ?: run {
            CobbleRankedMod.logger.warn("[PositionService] No saved position for player ${player.uuid}")
            return false
        }

        val server = ServiceLocator.server ?: run {
            CobbleRankedMod.logger.error("[PositionService] Server is null, cannot restore position for ${player.uuid}")
            clear(player.uuid)
            return false
        }

        val worldId = Identifier.tryParse(pos.worldId) ?: run {
            CobbleRankedMod.logger.error("[PositionService] Invalid world ID: ${pos.worldId} for player ${player.uuid}")
            clear(player.uuid)
            return false
        }
        val worldKey = RegistryKey.of(RegistryKeys.WORLD, worldId)
        val world = server.getWorld(worldKey) ?: run {
            CobbleRankedMod.logger.error("[PositionService] World not found: $worldId for player ${player.uuid}")
            clear(player.uuid)
            return false
        }

        CobbleRankedMod.logger.info("[PositionService] Restoring ${player.uuid} to $worldId at (${pos.x}, ${pos.y}, ${pos.z})")
        server.execute {
            try {
                player.teleport(world, pos.x, pos.y, pos.z, setOf(), pos.yaw, pos.pitch)
                CobbleRankedMod.logger.info("[PositionService] Successfully teleported ${player.uuid} to $worldId")
                clear(player.uuid)
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("Failed to teleport player ${player.uuid}: ${e.message}", e)
            }
        }
        return true
    }

    fun get(uuid: UUID): SavedPosition? = positions[uuid]

    fun clear(uuid: UUID) {
        positions.remove(uuid)
    }

    fun cleanupExpired() {
        val now = System.currentTimeMillis()
        positions.entries.removeIf { now - it.value.timestamp > TTL_MS }
    }

    fun clearAll() = positions.clear()
}
