package com.gashi.cobbleranked.feature.restriction

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.RestrictionProfile
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Restriction level for players during ranked activities.
 * Simplified to two phases: queue and arena.
 */
enum class RestrictionLevel {
    NONE,         // No restrictions
    QUEUE,        // In queue
    READY_CHECK,  // In match ready GUI
    ARENA         // In arena
}

/**
 * Service for managing player action restrictions.
 * Two phases: queue (waiting for match) and arena (teleport to battle end).
 */
object RestrictionService {
    private val playerLevels = ConcurrentHashMap<UUID, RestrictionLevel>()

    // FIX (audit C1): log every state transition. Stale restriction has been the silent
    // killer of multiple click flows — at least making the transitions visible in the log
    // lets us correlate "no click" complaints with state.
    private val logger = org.slf4j.LoggerFactory.getLogger(RestrictionService::class.java)

    fun setLevel(playerUuid: UUID, level: RestrictionLevel) {
        val previous = getLevel(playerUuid)
        if (previous == level) return
        if (level == RestrictionLevel.NONE) {
            playerLevels.remove(playerUuid)
        } else {
            playerLevels[playerUuid] = level
        }
        logger.debug("[Restriction] {} : {} → {}", playerUuid, previous, level)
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

    // Item restrictions
    fun shouldBlockItemUse(uuid: UUID) = getProfile(uuid)?.blockItemUse ?: false
    fun shouldBlockItemDrop(uuid: UUID) = getProfile(uuid)?.blockItemDrop ?: false
    fun shouldBlockItemPickup(uuid: UUID) = getProfile(uuid)?.blockItemPickup ?: false
    fun shouldBlockEquipmentChange(uuid: UUID) = getProfile(uuid)?.blockEquipmentChange ?: false

    // Block restrictions
    fun shouldBlockBlockBreak(uuid: UUID) = getProfile(uuid)?.blockBlockBreak ?: false
    fun shouldBlockBlockPlace(uuid: UUID) = getProfile(uuid)?.blockBlockPlace ?: false
    fun shouldBlockBlockInteract(uuid: UUID) = getProfile(uuid)?.blockBlockInteract ?: false
    fun shouldBlockContainerAccess(uuid: UUID) = getProfile(uuid)?.blockContainerAccess ?: false
    fun shouldBlockWorkstationAccess(uuid: UUID) = getProfile(uuid)?.blockWorkstationAccess ?: false

    // Entity restrictions
    fun shouldBlockEntityInteract(uuid: UUID) = getProfile(uuid)?.blockEntityInteract ?: false
    fun shouldBlockEntityDamage(uuid: UUID) = getProfile(uuid)?.blockEntityDamage ?: false
    fun shouldBlockEntityMount(uuid: UUID) = getProfile(uuid)?.blockEntityMount ?: false

    // Combat restrictions
    fun shouldBlockPvp(uuid: UUID) = getProfile(uuid)?.blockPvp ?: false
    fun shouldBlockPve(uuid: UUID) = getProfile(uuid)?.blockPve ?: false
    fun shouldBlockProjectileLaunch(uuid: UUID) = getProfile(uuid)?.blockProjectileLaunch ?: false

    // Movement restrictions
    fun shouldBlockTeleport(uuid: UUID) = getProfile(uuid)?.blockTeleport ?: false
    fun shouldBlockPortalUse(uuid: UUID) = getProfile(uuid)?.blockPortalUse ?: false
    fun shouldBlockFlight(uuid: UUID) = getProfile(uuid)?.blockFlight ?: false

    // System restrictions
    fun shouldBlockPcAccess(uuid: UUID) = getProfile(uuid)?.blockPcAccess ?: false
    fun shouldBlockMoveSwap(uuid: UUID) = getProfile(uuid)?.blockMoveSwap ?: false
    fun isCommandBlocked(uuid: UUID, command: String): Boolean {
        // The FancyMenu match screens (ready check, team and lead selection) answer with these commands while the
        // player is restricted; they only act on the player's own active match step (RankedMenu re-checks it).
        val c = command.trim().removePrefix("/").lowercase()
        if (PASO_MENU.matches(c)) return false
        // 2.3.4 · the arena profile blocks "ranked"/"casual", so a player who closed the selection screen (Esc, or
        // another plugin's window) had no way back. The bare commands only reopen the active step (RankedCommand /
        // CasualCommand), so they pass while one is waiting; during the battle itself they stay blocked.
        if (REABRIR.matches(c) && com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.tienePaso(uuid)) return false
        return getProfile(uuid)?.isCommandBlocked(command) ?: false
    }

    // 2.4.46 · the mod-drawn room (x3) sends the same step commands with an attempt mark at the end; 2.4.50 · and
    // «abandonar <matchId>» (Salir), which only acts on the own match before the battle (AbandonoSala)
    internal val PASO_MENU = Regex("(cobbleranked:)?ranked menu (listo|equipo|lider|abandonar)( [a-z0-9-]{1,40}){0,3}( x3:[0-9a-f]{8}\\.[0-9a-f]{8}\\.[0-9a-f]{8})?")
    private val REABRIR = Regex("(cobbleranked:)?(ranked|ranked menu|casual)")

    /**
     * Check if action is blocked and send message to player if so.
     */
    fun checkBlocked(player: ServerPlayerEntity, check: (UUID) -> Boolean, messageKey: String): Boolean {
        if (check(player.uuid)) {
            // Message sending can be added via language system
            return true
        }
        return false
    }
}
