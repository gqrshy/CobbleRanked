package com.gashi.cobbleranked.feature.arena

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import net.minecraft.registry.RegistryKey
import net.minecraft.registry.RegistryKeys
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.Identifier
import net.minecraft.world.chunk.ChunkStatus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages player positions for teleportation after battles.
 */
object PositionService {
    private val positions = ConcurrentHashMap<UUID, SavedPosition>()
    private const val TTL_MS = 3600_000L // 1 hour

    data class SavedPosition(
        val x: Double,
        val y: Double,
        val z: Double,
        val yaw: Float,
        val pitch: Float,
        val worldId: String,
        val timestamp: Long = System.currentTimeMillis()
    )

    /**
     * Save player's current position.
     */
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

    /**
     * Restore player to their saved position.
     * Does NOT remove the position - caller must call clear() after successful teleport.
     */
    /**
     * @param clearOnSuccess forget the saved position only once the teleport has actually happened,
     *        so a failed or abandoned restore (chunk load, disconnect) can be retried later.
     */
    fun restore(player: ServerPlayerEntity, clearOnSuccess: Boolean = false): Boolean {
        val pos = positions[player.uuid] ?: run {
            CobbleRankedMod.logger.warn("[PositionService] No saved position for player ${player.uuid}")
            return false
        }

        val server = ServiceLocator.server ?: run {
            CobbleRankedMod.logger.error("[PositionService] Server is null, cannot restore position for ${player.uuid}")
            return false
        }

        val worldId = Identifier.of(pos.worldId) ?: run {
            CobbleRankedMod.logger.error("[PositionService] Invalid world ID: ${pos.worldId} for player ${player.uuid}")
            return false
        }
        val worldKey = RegistryKey.of(RegistryKeys.WORLD, worldId)
        val world = server.getWorld(worldKey) ?: run {
            CobbleRankedMod.logger.error("[PositionService] World not found: $worldId for player ${player.uuid}")
            return false
        }

        CobbleRankedMod.logger.info("[PositionService] Restoring ${player.uuid} to $worldId at (${pos.x}, ${pos.y}, ${pos.z})")
        // FIX Watchdog (crash 29-may): pre-cargar el chunk destino ASÍNCRONO antes de teleportar.
        // Antes era player.teleport directo en el hilo principal; si el chunk destino no estaba generado
        // (p.ej. el jugador entró en cola desde terreno virgen fuera del pre-gen), la carga síncrona del
        // chunk colgaba el hilo principal hasta el Watchdog. Ahora c2me lo genera en sus workers y solo
        // teleportamos cuando el future del chunk completa -> el hilo principal nunca se bloquea.
        server.execute {
            val cx = Math.floor(pos.x).toInt() shr 4
            val cz = Math.floor(pos.z).toInt() shr 4
            world.chunkManager.getChunkFutureSyncOnMainThread(cx, cz, ChunkStatus.FULL, true)
                .whenComplete { _, _ ->
                    server.execute {
                        try {
                            // Restoring a player to where they were before the match is our own
                            // teleport; the restriction may not be lifted yet when this runs.
                            com.gashi.cobbleranked.feature.restriction.TeleportGuard.allowing(player.uuid) {
                                player.teleport(world, pos.x, pos.y, pos.z, setOf(), pos.yaw, pos.pitch)
                            }
                            CobbleRankedMod.logger.info("[PositionService] Successfully teleported ${player.uuid} to $worldId")
                            if (clearOnSuccess) positions.remove(player.uuid, pos)
                        } catch (e: Exception) {
                            CobbleRankedMod.logger.error("Failed to teleport player ${player.uuid}: ${e.message}", e)
                        }
                    }
                }
        }
        return true
    }

    /**
     * Synchronous restore for SERVER_STOPPING: the deferred [restore] would be queued on a server
     * that never ticks again, leaving the player saved inside the arena. Must run on the server
     * thread. Returns true if the player was moved.
     */
    fun restoreNow(player: ServerPlayerEntity): Boolean {
        val pos = positions[player.uuid] ?: return false
        val server = ServiceLocator.server ?: return false
        val worldId = Identifier.tryParse(pos.worldId) ?: return false
        val world = server.getWorld(RegistryKey.of(RegistryKeys.WORLD, worldId)) ?: return false
        return try {
            com.gashi.cobbleranked.feature.restriction.TeleportGuard.allowing(player.uuid) {
                player.teleport(world, pos.x, pos.y, pos.z, setOf(), pos.yaw, pos.pitch)
            }
            true
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[PositionService] Shutdown restore failed for ${player.uuid}: ${e.message}", e)
            false
        }
    }

    /**
     * Get saved position without removing.
     */
    fun get(uuid: UUID): SavedPosition? = positions[uuid]

    /**
     * Clear saved position.
     */
    fun clear(uuid: UUID) {
        positions.remove(uuid)
    }

    /**
     * Clear expired entries.
     */
    fun cleanupExpired() {
        val now = System.currentTimeMillis()
        positions.entries.removeIf { now - it.value.timestamp > TTL_MS }
    }

    fun clearAll() = positions.clear()
}
