package com.gashi.cobbleranked.integration.fabric

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.core.model.match.MatchState
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.screen.LeadSelectionGui
import com.gashi.cobbleranked.presentation.gui.screen.MatchReadyGui
import com.gashi.cobbleranked.presentation.gui.screen.TeamSelectionGui
import com.google.gson.Gson
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID

/**
 * Handles player connection and disconnection events.
 */
object PlayerConnectionListener {

    fun register() {
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            handleDisconnect(handler.player)
        }

        ServerPlayConnectionEvents.JOIN.register { handler, _, _ ->
            handleJoin(handler.player)
        }
    }

    private fun handleDisconnect(player: ServerPlayerEntity) {
        val uuid = player.uuid

        MusicService.stopAll(player)

        // Clear restrictions
        RestrictionService.clear(uuid)

        cleanupRedisMatchReady(uuid)

        // Clean up GUI states (prevents memory leak and stale CompletableDeferreds)
        MatchReadyGui.cleanupResult(uuid)
        TeamSelectionGui.clearState(uuid)
        LeadSelectionGui.clearState(uuid)

        // Remove from queue
        ServiceLocator.queueManager.removeFromQueue(uuid)

        // Handle active match forfeit
        handleMatchForfeit(uuid)
    }

    private fun handleMatchForfeit(uuid: UUID) {
        val match = ServiceLocator.battleStateManager.getAllMatches()
            .firstOrNull { match -> match.players.any { it.uuid == uuid } }
            ?: return

        // Process forfeit for TeamSelection, Starting, and InProgress states
        // Preparing state: player hasn't committed yet (MatchReadyGui), let cancelMatch handle it
        val state = match.state
        if (state is MatchState.Preparing) return

        // Determine winner and loser
        val winnerUuids = match.players.filter { it.uuid != uuid }.map { it.uuid }
        val loserUuids = listOf(uuid)

        // ELO calculation is handled by EndHandler - don't duplicate here
        val result = MatchResult(
            winnerUuids = winnerUuids,
            loserUuids = loserUuids,
            reason = EndReason.DISCONNECT
        )

        ServiceLocator.battleCoordinator.endMatch(match.id, result)
    }

    private fun handleJoin(player: ServerPlayerEntity) {
        val uuid = player.uuid

        // Clear stale restrictions - if player is not in queue/match, remove any leftover restrictions
        cleanupStaleRestrictions(uuid)

        // Cross-server: Check for pending battle result
        checkAndDisplayBattleResult(player)

        // Cross-server: Check if this is a battle server arrival for pending match
        ServiceLocator.crossServerManager?.onPlayerJoinBattleServer(player)

        // Notify the player about unclaimed rewards waiting in PendingRewardsGui.
        notifyPendingRewards(player)
    }

    /**
     * If the player has any unclaimed rewards in the `pending_rewards` table, send a
     * clickable chat notification a couple of seconds after they join so they don't
     * miss it. Click runs `/ranked` so they land on the main GUI; from there the chest
     * icon opens the PendingRewardsGui where they can claim.
     */
    private fun notifyPendingRewards(player: ServerPlayerEntity) {
        val rewardManager = ServiceLocator.rewardManager ?: return
        ServiceLocator.modScope.launch {
            try {
                // Small delay so the message doesn't get swallowed by login spam (other mods writing too).
                delay(2500)
                val pending = rewardManager.getPendingRewards(player.uuid)
                if (pending.isEmpty()) return@launch

                ServiceLocator.server?.execute {
                    if (player.isRemoved) return@execute
                    val hoverText = net.minecraft.text.Text.literal(
                        LangService.getColored("pending_rewards_notify_hover")
                    )
                    val message = net.minecraft.text.Text.literal(
                        LangService.getColored("pending_rewards_notify_join", "{count}" to pending.size.toString())
                    ).styled { style ->
                        style
                            .withClickEvent(net.minecraft.text.ClickEvent(
                                net.minecraft.text.ClickEvent.Action.RUN_COMMAND, "/ranked"
                            ))
                            .withHoverEvent(net.minecraft.text.HoverEvent(
                                net.minecraft.text.HoverEvent.Action.SHOW_TEXT, hoverText
                            ))
                    }
                    player.sendMessage(message)
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.debug("[Rewards] notifyPendingRewards failed for ${player.uuid}: ${e.message}")
            }
        }
    }

    /**
     * Clean up stale restrictions for players who are not actually in queue or match.
     * This handles edge cases where restrictions might persist due to crashes or bugs.
     */
    private fun cleanupStaleRestrictions(uuid: UUID) {
        if (!RestrictionService.isRestricted(uuid)) return

        val isInQueue = ServiceLocator.queueManager.isInQueue(uuid)
        val isInMatch = ServiceLocator.battleCoordinator.isInMatch(uuid)

        if (!isInQueue && !isInMatch) {
            CobbleRankedMod.logger.info("[Cleanup] Cleared stale restriction for player $uuid (not in queue/match)")
            RestrictionService.clear(uuid)
        }
    }

    /**
     * Clean up stale Redis match_ready state on disconnect.
     */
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

    /**
     * Check Redis for pending battle result and display it.
     * This handles cross-server mode where results are saved to Redis
     * and displayed when player returns to their origin server.
     */
    private fun checkAndDisplayBattleResult(player: ServerPlayerEntity) {
        val crossServerManager = ServiceLocator.crossServerManager ?: return
        if (!crossServerManager.isEnabled) return

        val redisManager = crossServerManager.getRedisManager() ?: return

        ServiceLocator.modScope.launch {
            try {
                val resultKey = "battle_result:${player.uuid}"
                val resultJson = redisManager.get(resultKey)

                if (resultJson != null && resultJson.isNotBlank()) {
                    @Suppress("UNCHECKED_CAST")
                    val resultMap = Gson().fromJson(resultJson, Map::class.java) as Map<String, Any>

                    val isWinner = resultMap["isWinner"] as Boolean
                    val eloChange = (resultMap["eloChange"] as Number).toInt()
                    @Suppress("UNCHECKED_CAST")
                    val rewardCommands = (resultMap["rewardCommands"] as? List<String>) ?: emptyList()

                    // Wait 2 seconds before displaying
                    delay(2000)

                    // Display result on server thread
                    ServiceLocator.server?.execute {
                        if (!player.isRemoved) {
                            if (isWinner) {
                                val eloChangeText = LangService.getColored("battle_result_elo_gain",
                                    "{elo_change}" to eloChange.toString())
                                player.sendMessage(LangService.getText("battle_result_victory"))
                                player.sendMessage(LangService.getText("battle_result_elo_change",
                                    "{battle_elo_change}" to eloChangeText))
                            } else {
                                val eloChangeText = LangService.getColored("battle_result_elo_loss",
                                    "{elo_change}" to eloChange.toString())
                                player.sendMessage(LangService.getText("battle_result_defeat"))
                                player.sendMessage(LangService.getText("battle_result_elo_change",
                                    "{battle_elo_change}" to eloChangeText))
                            }

                            // Execute reward commands after result display
                            executeRewardCommands(player, rewardCommands)

                            CobbleRankedMod.logger.info("[CrossServer] Displayed pending battle result for ${player.name.string}")
                        }
                    }

                    // Delete result from Redis
                    redisManager.delete(resultKey)
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[CrossServer] Error checking battle result for ${player.name.string}: ${e.message}", e)
            }
        }
    }

    /**
     * Execute reward commands for a player with placeholder replacement.
     * Placeholders: {player} -> player name, {uuid} -> player UUID
     */
    private fun executeRewardCommands(player: ServerPlayerEntity, commands: List<String>) {
        if (commands.isEmpty()) return
        val server = ServiceLocator.server ?: return
        val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")

        commands.forEach { cmd ->
            val processedCommand = cmd
                .replace("{player}", safeName)
                .replace("{uuid}", player.uuidAsString)
            com.gashi.cobbleranked.integration.arclight.CommandExecutor.execute(server, processedCommand)
        }
    }
}
