package com.gashi.cobbleranked.integration.fabric

import com.gashi.cobbleranked.util.AsyncExecutor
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
            com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.olvidar(handler.player.uuid)
            com.gashi.cobbleranked.presentation.fancymenu.RankedX3.olvida(handler.player.uuid)
            com.gashi.cobbleranked.presentation.fancymenu.Fm.olvidar(handler.player.uuid)
        }

        ServerPlayConnectionEvents.JOIN.register { handler, _, _ ->
            com.gashi.cobbleranked.feature.battle.WinTradeGuard.rememberIp(handler.player)
            val joinedUuid = handler.player.uuid
            ServiceLocator.modScope.launch {
                com.gashi.cobbleranked.feature.battle.WinTradeGuard.notifyRetentionOnJoin(joinedUuid)
            }
            handleJoin(handler.player)
            com.gashi.cobbleranked.presentation.fancymenu.Fm.olvidar(handler.player.uuid)
        }
    }

    private fun handleDisconnect(player: ServerPlayerEntity) {
        val uuid = player.uuid

        // 2.4.17 · First of all: the selector may notice the player is gone at any moment from here on.
        runCatching { ServiceLocator.battleCoordinator.noteDisconnect(uuid) }

        MusicService.stopAll(player)

        // Drop the cosmetic cache for this player.
        com.gashi.cobbleranked.feature.cosmetics.CosmeticService.clearCache(uuid)

        // Clear restrictions
        RestrictionService.clear(uuid)

        cleanupRedisMatchReady(uuid)

        // Clean up GUI states (prevents memory leak and stale CompletableDeferreds)
        MatchReadyGui.cleanupResult(uuid)
        TeamSelectionGui.clearState(uuid)
        LeadSelectionGui.clearState(uuid)

        // Remove from queue
        ServiceLocator.queueManager.removeFromQueue(uuid)

        // Handle active match forfeit. On Arclight this event can arrive on a Netty IO thread
        // (production logs: "[Netty Epoll Server IO #23/INFO] ... Ending match ... DISCONNECT"),
        // while the server thread may be ending the same battle; the result is decided on the
        // server thread so both paths are serialised and endMatch's guard sees them in order.
        AsyncExecutor.runOnMainThread { handleMatchForfeit(uuid) }
    }

    private fun handleMatchForfeit(uuid: UUID) {
        val match = ServiceLocator.battleStateManager.getAllMatches()
            .firstOrNull { match -> match.players.any { it.uuid == uuid } }
            ?: return

        val state = match.state

        // Preparing: el jugador aun no confirmo (MatchReadyGui) -> lo gestiona cancelMatch, sin ELO.
        if (state is MatchState.Preparing) return

        // FIX (audit #1, parte A): una desconexion ANTES de que empiece el combate no debe puntuar.
        // En TeamSelection / LeadSelection todavia no se ha lanzado un solo Pokemon (el battle se crea
        // en StartHandler, ya en estado Starting), asi que aplicar una derrota ranked completa por
        // caerse eligiendo equipo/leads es ELO regalado — la ventana es de ~90s por partida y, con el
        // 9-13% de caidas medido en las regiones, es el camino frecuente. Listas vacias ->
        // EndHandler.handle sale por handleDraw: sin ELO y sin fleeCount. Starting e InProgress SI
        // puntuan (ya hay combate real).
        val result = when (state) {
            is MatchState.TeamSelection, is MatchState.LeadSelection ->
                MatchResult(emptyList(), emptyList(), EndReason.ADMIN_CANCEL)
            else ->
                MatchResult(
                    winnerUuids = match.players.filter { it.uuid != uuid }.map { it.uuid },
                    loserUuids = listOf(uuid),
                    reason = EndReason.DISCONNECT
                )
        }

        // 2.4.12 · A disconnect during selection is stored as DISCONNECT by telemetry (the game keeps ADMIN_CANCEL).
        val inSelection = state is MatchState.TeamSelection || state is MatchState.LeadSelection
        ServiceLocator.battleCoordinator.closeMatch(
            match.id, result,
            telemetryReason = if (inSelection) com.gashi.cobbleranked.feature.telemetry.TelemetryEndReason.DISCONNECT else null
        )
    }

    private fun handleJoin(player: ServerPlayerEntity) {
        val uuid = player.uuid

        // Clear stale restrictions - if player is not in queue/match, remove any leftover restrictions
        cleanupStaleRestrictions(uuid)

        // A player who disconnected mid-match was saved by the game inside the arena. Their
        // pre-match position is still remembered (for up to an hour): send them back there.
        if (!ServiceLocator.battleCoordinator.isInMatch(uuid) &&
            com.gashi.cobbleranked.feature.arena.PositionService.get(uuid) != null
        ) {
            CobbleRankedMod.logger.info("[Join] ${player.name.string} left a match while offline; restoring pre-match position")
            // Keep it if the restore could not even be scheduled (e.g. that world is not loaded).
            com.gashi.cobbleranked.feature.arena.PositionService.restore(player, clearOnSuccess = true)
        }

        // Cross-server: Check for pending battle result
        checkAndDisplayBattleResult(player)

        // Cross-server: Check if this is a battle server arrival for pending match
        ServiceLocator.crossServerManager?.onPlayerJoinBattleServer(player)

        // Global queue: a rival arriving from another region, or a player coming back home.
        ServiceLocator.globalQueue?.onPlayerJoin(player)

        // Notify the player about unclaimed rewards waiting in PendingRewardsGui.
        notifyPendingRewards(player)

        // Warm the cosmetic cache so battle hooks never touch the DB mid-fight.
        if (ServiceLocator.config.cosmetics.enabled) {
            ServiceLocator.modScope.launch {
                com.gashi.cobbleranked.feature.cosmetics.CosmeticService.refreshCache(uuid)
            }
        }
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
        if (com.gashi.cobbleranked.feature.restriction.StaleRestriction.clearIfStale(uuid)) {
            CobbleRankedMod.logger.info("[Cleanup] Cleared stale restriction for player $uuid (not in queue/match)")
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
                // 2.1.5: consume the result atomically BEFORE paying. It used to be read, paid, then deleted with
                // errors swallowed: a failed delete left it in Redis to be paid again on the next join.
                val resultJson = redisManager.take(resultKey)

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

        // 2.4.27 · what the commands leave on the floor goes to the mailbox (EntregaPremios; a no-op off the server thread)
        com.gashi.cobbleranked.feature.reward.EntregaPremios.entregando(player, "resultado-pendiente") {
            commands.forEach { cmd ->
                val processedCommand = cmd
                    .replace("{player}", safeName)
                    .replace("{uuid}", player.uuidAsString)
                com.gashi.cobbleranked.integration.arclight.CommandExecutor.execute(server, processedCommand)
            }
        }
    }
}
