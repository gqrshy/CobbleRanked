package com.gashi.cobbleranked.presentation.notification

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text

object AdminNotification {

    fun notify(message: String, color: FormattingColor = FormattingColor.RED) {
        val server: MinecraftServer = ServiceLocator.server ?: run {
            CobbleRankedMod.logger.warn("[AdminNotification] Server not available, cannot notify: $message")
            return
        }

        val prefix = Text.literal(LangService.get("admin_notification_prefix")).formatted(FormattingColor.GOLD.formatting)
        val text = prefix.append(Text.literal(message).formatted(color.formatting))

        server.playerManager.playerList.forEach { player ->
            if (hasAdminPermission(player)) {
                player.sendMessage(text, false)
            }
        }

        CobbleRankedMod.logger.warn("[AdminNotification] $message")
    }

    fun notifyNoArenas() {
        notify(LangService.get("admin_notify_no_arenas"), FormattingColor.RED)
    }

    fun notifyArenasFull(queueSize: Long) {
        notify(LangService.get("admin_notify_arenas_full", "{queue_size}" to queueSize.toString()), FormattingColor.YELLOW)
    }

    fun notifyMatchmakingError(error: String) {
        notify(LangService.get("admin_notify_matchmaking_error", "{error}" to error), FormattingColor.RED)
    }

    fun notifyRedisUnavailable() {
        notify(LangService.get("admin_notify_redis_unavailable"), FormattingColor.RED)
    }

    fun notifyDatabaseUnavailable() {
        notify(LangService.get("admin_notify_database_unavailable"), FormattingColor.RED)
    }

    private fun hasAdminPermission(player: ServerPlayerEntity): Boolean {
        return player.hasPermissionLevel(2)
    }
}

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
