package com.gashi.cobbleranked.integration.discord

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.api.event.CobbleRankedEvents
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.infrastructure.discord.DiscordWebhookService
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.UUID

object DiscordNotificationListener {
    private val logger = LoggerFactory.getLogger("CobbleRanked-DiscordNotification")

    fun register() {
        CobbleRankedEvents.RANK_CHANGED.register { uuid, oldTier, newTier, format ->
            onRankChanged(uuid, oldTier, newTier, format)
        }
        logger.info("Discord notification listener registered")
    }

    private fun onRankChanged(uuid: UUID, oldTier: RankTier, newTier: RankTier, format: BattleFormat) {
        if (oldTier.ordinal >= newTier.ordinal) return
        val playerName = ServiceLocator.server?.playerManager?.getPlayer(uuid)?.name?.string
            ?: uuid.toString().take(8)
        val season = ServiceLocator.seasonManager?.currentSeason?.name ?: "Unknown"
        ServiceLocator.modScope.launch {
            DiscordWebhookService.sendRankUp(
                playerName, oldTier.name, newTier.name, format.name, season
            )
        }
    }
}
