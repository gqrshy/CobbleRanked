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

object AnnouncementService {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Announcement")

    fun broadcastSeasonAnnouncement() {
        val config = ServiceLocator.config.season.announcements
        if (!config.enabled) return

        val crossServerConfig = ServiceLocator.config.main.crossServer
        if (crossServerConfig.enabled && crossServerConfig.isBattleServer()) {
            return
        }

        val seasonManager = ServiceLocator.seasonManager ?: return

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
    ): Text {
        return when {
            remainingDays <= 0 -> {
                LangService.getText(
                    "season_announcement_last_day",
                    "{season_name}" to seasonName
                )
            }
            remainingDays <= 7 -> {
                LangService.getText(
                    "season_announcement_ending_soon",
                    "{season_name}" to seasonName,
                    "{remaining_days}" to remainingDays.toString()
                )
            }
            config.showRemainingDays -> {
                LangService.getText(
                    "season_announcement_active_remaining",
                    "{season_name}" to seasonName,
                    "{remaining_days}" to remainingDays.toString()
                )
            }
            else -> {
                LangService.getText(
                    "season_announcement_active",
                    "{season_name}" to seasonName
                )
            }
        }
    }

    private fun sendClickableMessage(player: ServerPlayerEntity, message: Text) {
        val hoverText = LangService.getText("season_periodic_announcement_hover")

        val text = Text.empty().setStyle(
            Style.EMPTY
                .withClickEvent(ClickEvent(ClickEvent.Action.RUN_COMMAND, "/ranked"))
                .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, hoverText))
        ).append(message)

        player.sendMessage(text, false)
    }
}
