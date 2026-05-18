package com.gashi.cobbleranked.feature.season

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.AnnouncementConfig
import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.ClickEvent
import net.minecraft.text.HoverEvent
import net.minecraft.text.Style
import net.minecraft.text.Text
import org.slf4j.LoggerFactory

/**
 * Service for broadcasting periodic season announcements to players.
 * Only runs on non-battle servers (lobby servers) in cross-server mode.
 */
object AnnouncementService {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Announcement")

    /**
     * Broadcasts season announcement to all online players.
     * Should be called periodically based on config interval.
     */
    fun broadcastSeasonAnnouncement() {
        val config = ServiceLocator.config.season.announcements
        if (!config.enabled) return

        // Only run on non-battle servers (lobby servers)
        val crossServerConfig = ServiceLocator.config.main.crossServer
        if (crossServerConfig.enabled && crossServerConfig.isBattleServer()) {
            return
        }

        val seasonManager = ServiceLocator.seasonManager ?: return

        // Don't announce during off-season
        if (seasonManager.isOffSeason()) {
            return
        }

        val season = seasonManager.currentSeason ?: return
        val remainingDays = seasonManager.getRemainingDays()

        val message = buildAnnouncementMessage(season.name, remainingDays, config)

        val server = ServiceLocator.server ?: return
        server.playerManager.playerList.forEach { player ->
            sendClickableMessage(player, message)
        }

        logger.debug("Broadcast season announcement to ${server.playerManager.playerList.size} players")
    }

    private fun buildAnnouncementMessage(
        seasonName: String,
        remainingDays: Int,
        config: AnnouncementConfig
    ): String {
        return when {
            remainingDays <= 0 -> {
                LangService.getColored(
                    "season_announcement_last_day",
                    "{season_name}" to seasonName
                )
            }
            remainingDays <= 7 -> {
                LangService.getColored(
                    "season_announcement_ending_soon",
                    "{season_name}" to seasonName,
                    "{remaining_days}" to remainingDays.toString()
                )
            }
            config.showRemainingDays -> {
                LangService.getColored(
                    "season_announcement_active_remaining",
                    "{season_name}" to seasonName,
                    "{remaining_days}" to remainingDays.toString()
                )
            }
            else -> {
                LangService.getColored(
                    "season_announcement_active",
                    "{season_name}" to seasonName
                )
            }
        }
    }

    private fun sendClickableMessage(player: ServerPlayerEntity, message: String) {
        val hoverText = LangService.getColored("season_periodic_announcement_hover")

        val text = Text.literal(message).setStyle(
            Style.EMPTY
                .withClickEvent(ClickEvent(ClickEvent.Action.RUN_COMMAND, "/ranked"))
                .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text.literal(hoverText)))
        )

        player.sendMessage(text, false)
    }
}
