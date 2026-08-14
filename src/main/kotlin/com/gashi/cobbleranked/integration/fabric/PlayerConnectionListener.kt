package com.gashi.cobbleranked.integration.fabric

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.core.model.match.MatchState
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.feature.arena.PositionService
import com.gashi.cobbleranked.presentation.gui.screen.LeadSelectionGui
import com.gashi.cobbleranked.presentation.gui.screen.MatchReadyGui
import com.gashi.cobbleranked.presentation.gui.screen.TeamSelectionGui
import com.google.gson.Gson
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID

object PlayerConnectionListener {

    fun register() {
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            try {
                handleDisconnect(handler.player)
            } catch (e: Throwable) {
                CobbleRankedMod.logger.error("[PlayerConnectionListener] Error during disconnect handling for ${handler.player.name.string}", e)
            }
        }

        ServerPlayConnectionEvents.JOIN.register { handler, _, _ ->
            try {
                handleJoin(handler.player)
            } catch (e: Throwable) {
                CobbleRankedMod.logger.error("[PlayerConnectionListener] Error during join handling for ${handler.player.name.string}", e)
            }
        }
    }

    private fun handleDisconnect(player: ServerPlayerEntity) {
        val uuid = player.uuid

        MusicService.stopAll(player)

        RestrictionService.clear(uuid)

        cleanupRedisMatchReady(uuid)

        MatchReadyGui.cleanupResult(uuid)
        TeamSelectionGui.clearState(uuid)
        LeadSelectionGui.clearState(uuid)

        ServiceLocator.queueManager.removeFromQueue(uuid)

        handleMatchForfeit(uuid)
    }

    private fun handleMatchForfeit(uuid: UUID) {
        val match = ServiceLocator.battleStateManager.getAllMatches()
            .firstOrNull { match -> match.players.any { it.uuid == uuid } }
            ?: return

        val state = match.state
        if (state is MatchState.Preparing) return

        val winnerUuids = match.players.filter { it.uuid != uuid }.map { it.uuid }
        val loserUuids = listOf(uuid)

        val result = MatchResult(
            winnerUuids = winnerUuids,
            loserUuids = loserUuids,
            reason = EndReason.DISCONNECT
        )

        ServiceLocator.battleCoordinator.endMatch(match.id, result)
    }

    private fun handleJoin(player: ServerPlayerEntity) {
        val uuid = player.uuid

        cleanupStaleRestrictions(uuid)

        checkAndDisplayBattleResult(player)

        ServiceLocator.crossServerManager?.onPlayerJoinBattleServer(player)

        ServiceLocator.modScope.launch {
            ServiceLocator.rewardManager.replayCommandsIfPending(player)
        }
    }

    private fun cleanupStaleRestrictions(uuid: UUID) {
        if (!RestrictionService.isRestricted(uuid)) return

        val isInQueue = ServiceLocator.queueManager.isInQueue(uuid)
        val isInMatch = ServiceLocator.battleCoordinator.isInMatch(uuid)

        if (!isInQueue && !isInMatch) {
            CobbleRankedMod.logger.info("[Cleanup] Cleared stale restriction for player $uuid (not in queue/match)")
            RestrictionService.clear(uuid)
        }
    }

    private fun cleanupRedisMatchReady(uuid: UUID) {
        val crossServerManager = ServiceLocator.crossServerManager ?: return
        if (!crossServerManager.isEnabled) return
        val redisManager = crossServerManager.getRedisManager() ?: return

        try {
            redisManager.delete("match_ready:$uuid")
        } catch (e: Exception) {
            CobbleRankedMod.logger.debug("[Disconnect] Failed to cleanup match_ready for $uuid: ${e.message}")
        }
    }

    private fun checkAndDisplayBattleResult(player: ServerPlayerEntity) {
        val crossServerManager = ServiceLocator.crossServerManager ?: return
        if (!crossServerManager.isEnabled) return

        val redisManager = crossServerManager.getRedisManager() ?: return

        ServiceLocator.modScope.launch {
            try {
                val resultKey = "battle_result:${player.uuid}"
                val resultJson = redisManager.getAndDelete(resultKey)

                if (resultJson != null && resultJson.isNotBlank()) {
                    @Suppress("UNCHECKED_CAST")
                    val resultMap = Gson().fromJson(resultJson, Map::class.java) as Map<String, Any>

                    val isWinner = resultMap["isWinner"] as Boolean
                    val eloChange = (resultMap["eloChange"] as Number).toInt()
                    val isRanked = (resultMap["isRanked"] as? Boolean) ?: false
                    val isDraw = (resultMap["isDraw"] as? Boolean) ?: false
                    val eloBefore = (resultMap["eloBefore"] as? Number)?.toInt() ?: 0
                    val eloAfter = (resultMap["eloAfter"] as? Number)?.toInt() ?: 0
                    val myAlive = (resultMap["myAlive"] as? Number)?.toInt() ?: 0
                    val opponentAlive = (resultMap["opponentAlive"] as? Number)?.toInt() ?: 0
                    val myHp = (resultMap["myHp"] as? Number)?.toInt() ?: 0
                    val opponentHp = (resultMap["opponentHp"] as? Number)?.toInt() ?: 0
                    @Suppress("UNCHECKED_CAST")
                    val rewardCommands = (resultMap["rewardCommands"] as? List<String>) ?: emptyList()

                    delay(2000)

                    ServiceLocator.server?.execute {
                        if (!player.isRemoved) {
                            if (isDraw) {
                                player.sendMessage(LangService.getText("battle_result_draw_message"))
                            } else if (isWinner) {
                                player.sendMessage(LangService.getText("battle_result_victory"))
                            } else {
                                player.sendMessage(LangService.getText("battle_result_defeat"))
                            }
                            if (isRanked && !isDraw) {
                                val changeText = if (eloChange >= 0) {
                                    LangService.getRaw("battle_result_elo_gain", "{elo_change}" to eloChange.toString())
                                } else {
                                    LangService.getRaw("battle_result_elo_loss", "{elo_change}" to (-eloChange).toString())
                                }
                                player.sendMessage(LangService.getText("battle_result_elo_summary",
                                    "{before}" to eloBefore.toString(),
                                    "{after}" to eloAfter.toString(),
                                    "{change}" to changeText))
                                player.sendMessage(LangService.getText("battle_result_remaining_header"))
                                player.sendMessage(LangService.getText("battle_result_remaining_self",
                                    "{count}" to myAlive.toString(),
                                    "{hp}" to myHp.toString()))
                                player.sendMessage(LangService.getText("battle_result_remaining_opponent",
                                    "{count}" to opponentAlive.toString(),
                                    "{hp}" to opponentHp.toString()))
                            }

                            executeRewardCommands(player, rewardCommands)

                            if (PositionService.restore(player)) {
                                CobbleRankedMod.logger.info("[CrossServer] Restored position for ${player.name.string} after battle")
                                PositionService.clear(player.uuid)
                            }

                            CobbleRankedMod.logger.info("[CrossServer] Displayed pending battle result for ${player.name.string}")
                        }
                    }
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[CrossServer] Error checking battle result for ${player.name.string}: ${e.message}", e)
            }
        }
    }

    private fun executeRewardCommands(player: ServerPlayerEntity, commands: List<String>) {
        if (commands.isEmpty()) return
        val server = ServiceLocator.server ?: return
        val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")

        commands.forEach { cmd ->
            val processedCommand = cmd
                .replace("{player}", safeName)
                .replace("{uuid}", player.uuidAsString)
            // BukkitBridge first (Arclight/Vault/LP), fall back to the Fabric command manager.
            if (!com.gashi.cobbleranked.integration.bukkit.BukkitBridge.dispatchCommand(processedCommand, player.uuid)) {
                server.commandManager.executeWithPrefix(server.commandSource, processedCommand)
            }
        }
    }
}
