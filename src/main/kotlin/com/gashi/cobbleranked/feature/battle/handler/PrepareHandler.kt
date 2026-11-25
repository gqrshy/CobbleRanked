package com.gashi.cobbleranked.feature.battle.handler

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchType
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.screen.MatchReadyGui
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket
import net.minecraft.network.packet.s2c.play.TitleS2CPacket
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID

class PrepareHandler {
    private val config get() = ServiceLocator.config.battle

    suspend fun handle(match: Match): Boolean {
        val players = match.players.mapNotNull { getPlayer(it.uuid) }
        if (players.size != match.players.size) { com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id); return false }

        val readyTimeoutSeconds = config.timers.matchReadySeconds
        val isRanked = match.type == MatchType.RANKED

        // Show "Match Found!" title for 5 seconds
        ServiceLocator.server?.execute {
            val titleTimes = TitleFadeS2CPacket(10, 100, 10) // 0.5s fade in, 5s stay, 0.5s fade out
            val titlePacket = TitleS2CPacket(LangService.getText("match_found_title"))
            players.forEach { player ->
                if (!player.isRemoved) {
                    player.networkHandler.sendPacket(titleTimes)
                    player.networkHandler.sendPacket(titlePacket)
                }
            }
        }

        // Small delay before playing sound
        delay(50)

        // Play match found sound (must be on server thread)
        ServiceLocator.server?.execute {
            players.forEach { player ->
                if (!player.isRemoved) {
                    SoundUtil.playMatchFound(player)
                }
            }
        }

        // Wait 5 seconds before opening Ready GUI
        delay(5000)

        // Create result deferreds for both players
        val player1 = players[0]
        val player2 = players[1]
        val result1Deferred = MatchReadyGui.createResultDeferred(player1.uuid)
        val result2Deferred = MatchReadyGui.createResultDeferred(player2.uuid)

        // Open MatchReadyGui for both players on main thread
        ServiceLocator.server?.execute {
            // Close any open screens before the ready GUI opens
            player1.closeHandledScreen()
            player2.closeHandledScreen()

            MatchReadyGui(
                player = player1,
                opponentUuid = player2.uuid,
                timeoutSeconds = readyTimeoutSeconds,
                matchFormat = match.format,
                isRanked = isRanked
            ).open()

            MatchReadyGui(
                player = player2,
                opponentUuid = player1.uuid,
                timeoutSeconds = readyTimeoutSeconds,
                matchFormat = match.format,
                isRanked = isRanked
            ).open()
        }

        // Wait for both results
        return coroutineScope {
            val result1 = async { result1Deferred.await() }
            val result2 = async { result2Deferred.await() }

            val r1 = result1.await()
            val r2 = result2.await()

            // Both must be BOTH_READY for success
            val ok = r1 == MatchReadyGui.ReadyResult.BOTH_READY && r2 == MatchReadyGui.ReadyResult.BOTH_READY
            // 2.4.18 · Both taken (no short-circuit): a ready screen closed by a disconnect is a DISCONNECT.
            val left1 = MatchReadyGui.takeLeft(player1.uuid)
            val left2 = MatchReadyGui.takeLeft(player2.uuid)
            if (!ok && (left1 || left2)) com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id)
            ok
        }
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(uuid)
}
