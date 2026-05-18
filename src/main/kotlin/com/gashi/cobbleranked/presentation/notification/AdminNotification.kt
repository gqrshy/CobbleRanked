package com.gashi.cobbleranked.presentation.notification

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text

/**
 * Sends notifications to online admins (permission level 2+).
 * Used for critical system alerts like arena issues, Redis/Database failures, etc.
 */
object AdminNotification {

    /**
     * Send a notification message to all online admins.
     * @param message The notification message
     * @param color The text color (default: RED)
     */
    fun notify(message: String, color: FormattingColor = FormattingColor.RED) {
        val server: MinecraftServer = ServiceLocator.server ?: run {
            CobbleRankedMod.logger.warn("[AdminNotification] Server not available, cannot notify: $message")
            return
        }

        val prefix = Text.literal("[CobbleRanked] ").formatted(FormattingColor.GOLD.formatting)
        val text = prefix.append(Text.literal(message).formatted(color.formatting))

        server.playerManager.playerList.forEach { player ->
            if (hasAdminPermission(player)) {
                player.sendMessage(text, false)
            }
        }

        CobbleRankedMod.logger.warn("[AdminNotification] $message")
    }

    /**
     * Notify admins that no arenas are configured.
     */
    fun notifyNoArenas() {
        notify(
            "No arenas configured! Matchmaking cannot proceed. Use /rankedadmin arena create to set up arenas.",
            FormattingColor.RED
        )
    }

    /**
     * Notify admins that all arenas are occupied.
     * @param queueSize Number of players waiting in queue
     */
    fun notifyArenasFull(queueSize: Long) {
        notify(
            "All arenas are occupied! $queueSize players are waiting in queue. Consider adding more arenas.",
            FormattingColor.YELLOW
        )
    }

    /**
     * Notify admins of a matchmaking error.
     * @param error The error message
     */
    fun notifyMatchmakingError(error: String) {
        notify("Matchmaking error occurred: $error", FormattingColor.RED)
    }

    /**
     * Notify admins that Redis connection failed.
     */
    fun notifyRedisUnavailable() {
        notify(
            "Redis connection failed! Cross-server matchmaking is disabled. Check Redis server status.",
            FormattingColor.RED
        )
    }

    /**
     * Notify admins that database connection failed.
     */
    fun notifyDatabaseUnavailable() {
        notify(
            "Database connection failed! Player stats cannot be saved. Check database server status.",
            FormattingColor.RED
        )
    }

    /**
     * Check if a player has admin permission (permission level 2+).
     * @param player The player to check
     * @return true if the player has admin permission
     */
    private fun hasAdminPermission(player: ServerPlayerEntity): Boolean {
        return player.hasPermissionLevel(2)
    }
}

/**
 * Text formatting colors for admin notifications.
 */
enum class FormattingColor(val formatting: net.minecraft.util.Formatting) {
    GOLD(net.minecraft.util.Formatting.GOLD),
    RED(net.minecraft.util.Formatting.RED),
    YELLOW(net.minecraft.util.Formatting.YELLOW),
    GREEN(net.minecraft.util.Formatting.GREEN),
    GRAY(net.minecraft.util.Formatting.GRAY),
    WHITE(net.minecraft.util.Formatting.WHITE),
    DARK_RED(net.minecraft.util.Formatting.DARK_RED),
    DARK_GRAY(net.minecraft.util.Formatting.DARK_GRAY)
}
