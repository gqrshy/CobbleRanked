package com.gashi.cobbleranked.presentation.gui.screen

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.createGuiItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.server.network.ServerPlayerEntity
import com.gashi.cobbleranked.feature.validation.TeamValidator
import com.gashi.cobbleranked.presentation.util.SoundUtil
import com.cobblemon.mod.common.Cobblemon
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * GUI state enum for state machine management.
 * Provides safe state transitions to prevent invalid state changes.
 */
private enum class GuiState {
    WAITING,   // Initial state, waiting for player to click ready
    READY,     // Player has clicked ready
    CLOSED     // GUI has been closed (ready completed, timeout, or canceled)
}

/**
 * Match ready confirmation GUI with countdown timer.
 * Both players must click ready within the timeout period.
 */
class MatchReadyGui(
    private val player: ServerPlayerEntity,
    internal val opponentUuid: UUID,
    private val timeoutSeconds: Int = 17,
    private val matchFormat: BattleFormat = BattleFormat.SINGLES,
    private val isRanked: Boolean = true,
    private val targetServer: String? = null  // For cross-server mode
) : SimpleGui(LangService.getColored("match_ready_title"), GuiConfigLoader.getReadyGuiConfig().rows) {

    private val guiConfig get() = GuiConfigLoader.getReadyGuiConfig()
    private val state = AtomicReference(GuiState.WAITING)
    // coerceAtLeast(5): a 0/negative matchReadySeconds would make the countdown loop never run, so
    // the timer would never complete the result deferred → both players stall until the 5-min global
    // timeout. Never let a misconfig disable the only per-player backstop.
    private var secondsRemaining = timeoutSeconds.coerceAtLeast(5)
    private var timerJob: Job? = null
    private var hasNotifiedOpponentReady = false

    init {
        activeGuis[player.uuid] = this
        // Set READY_CHECK restriction level
        com.gashi.cobbleranked.feature.restriction.RestrictionService.setLevel(player.uuid, com.gashi.cobbleranked.feature.restriction.RestrictionLevel.READY_CHECK)
        loadItems()
        startTimer()
    }

    override fun canPlayerClose(player: ServerPlayerEntity): Boolean = isClosed()

    // ---- FancyMenu view (RankedMenu): same state machine, drawn by the client's FancyMenu screen ----
    /** True when this player sees the FancyMenu ready screen instead of the chest. */
    @Volatile internal var enMenu = false
    internal val formatoMenu: BattleFormat get() = matchFormat
    internal val rankedMenu: Boolean get() = isRanked
    internal val segundosMenu: Int get() = secondsRemaining
    internal val totalMenu: Int get() = timeoutSeconds.coerceAtLeast(5)

    /** The FancyMenu «¡Confirmar!» button: the same transition as clicking the chest's ready item. */
    internal fun listoDesdeMenu() {
        if (!isPlayerReady() && !isClosed()) handleReadyClick()
    }

    private fun cerrarPantalla() {
        com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.cerrarPasoGui(player, enMenu)
    }

    private fun loadItems() {
        clearItems()
        updateTimerDisplay()

        val readyButton = if (isPlayerReady()) {
            // Pressed: ready material with enchant glow
            createGuiItem(guiConfig.readyButton.readyMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored(guiConfig.readyButton.readyDisplayname)))
                set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, guiConfig.readyButton.readyEnchantGlint)
            }
        } else {
            // Not pressed: not ready material
            createGuiItem(guiConfig.readyButton.notReadyMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored(guiConfig.readyButton.notReadyDisplayname)))
            }
        }

        setItem(guiConfig.readyButtonSlot, readyButton) {
            if (!isPlayerReady() && !isClosed()) {
                handleReadyClick()
            }
        }
        // FancyMenu view: refresh its countdown and ready state (variables only, the screen stays open).
        if (enMenu && !isClosed()) com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.listo(player, this, false)
    }

    private fun updateTimerDisplay() {
        val timerSlots = guiConfig.timerSlots
        val elapsed = (timerSlots.size - secondsRemaining).coerceIn(0, timerSlots.size)

        timerSlots.forEachIndexed { index, slot ->
            val item = if (index < elapsed) {
                // Expired timer
                createGuiItem(guiConfig.timer.expiredMaterial, customModelData = null).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal(" "))
                }
            } else {
                // Active timer
                createGuiItem(guiConfig.timer.activeMaterial, customModelData = null).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal(" "))
                }
            }
            setItem(slot, item)
        }
    }

    private fun handleReadyClick() {
        // Use state transition validation
        if (!tryTransition(GuiState.WAITING, GuiState.READY)) {
            return  // Already ready or closed
        }

        SoundUtil.playMatchAccept(player)
        loadItems()

        CobbleRankedMod.debugGui("[MatchReadyGui] ${player.name.string} clicked Ready, targetServer=$targetServer")

        // For cross-server mode, publish PLAYER_READY via Redis
        if (targetServer != null) {
            CobbleRankedMod.logger.info("[MatchReadyGui] Publishing ready for ${player.name.string} -> targetServer=$targetServer, opponent=$opponentUuid")
            CobbleRankedMod.debugMatchmaking("[MatchReadyGui] Ready clicked, publishing PLAYER_READY: ${player.uuid} -> $opponentUuid")
            ServiceLocator.crossServerManager?.publishPlayerReady(player.uuid, opponentUuid)
        } else {
            CobbleRankedMod.debugMatchmaking("[MatchReadyGui] Ready clicked (same server mode), checking both ready")
            checkBothReady()
        }
    }

    private fun startTimer() {
        timerJob = guiScope.launch {
            while (secondsRemaining > 0 && !isClosed()) {
                delay(1000)
                if (isClosed()) break

                secondsRemaining--
                ServiceLocator.server?.execute {
                    if (!player.isRemoved && !isClosed()) {
                        loadItems()

                        // Check for opponent ready and play notification sound
                        val opponentGui = activeGuis[opponentUuid]
                        if (opponentGui != null && opponentGui.isPlayerReady() && !hasNotifiedOpponentReady) {
                            hasNotifiedOpponentReady = true
                            SoundUtil.playOpponentReady(player)
                        }

                        // Play countdown sound with gradually increasing pitch
                        // Progress: 0.0 at start → 1.0 at end
                        val progress = (timeoutSeconds - secondsRemaining).toFloat() / timeoutSeconds.toFloat()
                        val volume = 0.7f + (progress * 0.6f)  // 0.7 → 1.3
                        val pitch = 0.7f + (progress * 0.6f)   // 0.7 → 1.3
                        val soundEntry = ServiceLocator.config.sounds.queue.readyCountdown
                        SoundUtil.playSound(player, soundEntry.copy(volume = volume, pitch = pitch))
                    }
                }

                if (secondsRemaining <= 0 && !isPlayerReady()) {
                    handleTimeout()
                }
            }

            // Fallback for Ready players: if timer ended but GUI wasn't closed by opponent notification,
            // wait a bit and close GUI to prevent permanent stuck state
            if (isPlayerReady() && !isClosed()) {
                // Wait up to 5 seconds for opponent's timeout notification to arrive
                delay(5000)
                if (!isClosed()) {
                    // Opponent's notification never arrived - close GUI as fallback
                    handleReadyPlayerFallbackTimeout()
                }
            }
        }
    }

    /**
     * Fallback timeout for players who clicked Ready but never received opponent timeout notification.
     * This prevents permanent GUI stuck state if the notification fails for any reason.
     */
    private fun handleReadyPlayerFallbackTimeout() {
        if (state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()
            ServiceLocator.server?.execute {
                player.sendMessage(LangService.getText("match_ready_opponent_timed_out"))
                player.playSound(SoundEvents.BLOCK_ANVIL_LAND, 1.0f, 1.0f)
                cerrarPantalla()

                // Re-queue the player since they were ready
                ServiceLocator.modScope.launch {
                    try {
                        // Validate party before re-queue
                        val party = Cobblemon.storage.getParty(player)
                        val partyList = party.toList()
                        val validationResult = TeamValidator.validate(partyList, matchFormat)
                        if (!validationResult.isValid) {
                            CobbleRankedMod.logger.warn("[MatchReadyGui] Player ${player.name.string} team no longer valid for re-queue: ${validationResult.errors.joinToString { it.reason }}")
                            return@launch
                        }

                        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
                            ?: run {
                                CobbleRankedMod.logger.warn("[MatchReadyGui] Cannot re-queue: no active season")
                                return@launch
                            }
                        requeueAfterCancel(seasonName)
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.warn("[MatchReadyGui] Re-queue after opponent timeout failed: ${e.message}", e)
                    }
                }
            }
            // Clear ready status from Redis
            clearReadyStatusInRedis()
            // Signal result and remove from map
            pendingResults.remove(player.uuid)?.complete(ReadyResult.CANCELED)
        }
    }

    private fun handleTimeout() {
        if (state.compareAndSet(GuiState.WAITING, GuiState.CLOSED) ||
            state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()

            // Only apply flee penalty if this player didn't ready
            if (isRanked && !isPlayerReady()) {
                // 2.4.50 · The same penalty as «Salir» from the room (one place for both).
                ServiceLocator.modScope.launch {
                    com.gashi.cobbleranked.feature.battle.AbandonoSala.castigaHuida(player.uuid, matchFormat, "MatchReadyGui")
                }
            }

            // Clear ready status from Redis
            clearReadyStatusInRedis()

            // Cross-server mode: Publish match canceled to Redis
            val crossServer = ServiceLocator.crossServerManager
            if (crossServer?.isEnabled == true) {
                crossServer.publishMatchCanceled(player.uuid, opponentUuid, player.name.string, "timeout")
            }

            ServiceLocator.server?.execute {
                player.sendMessage(LangService.getText("match_ready_timed_out"))
                player.playSound(SoundEvents.BLOCK_ANVIL_LAND, 1.0f, 1.0f)
                cerrarPantalla()

                // Notify opponent - if they were ready, they should be re-queued
                val opponentGui = activeGuis[opponentUuid]
                if (opponentGui != null) {
                    val opponentWasReady = opponentGui.isPlayerReady()
                    opponentGui.onMatchCanceledByOpponentTimeout(opponentWasReady)
                }
            }

            // Signal result and remove from map
            pendingResults.remove(player.uuid)?.complete(ReadyResult.TIMEOUT)
        }
    }

    private fun checkBothReady() {
        val opponentGui = activeGuis[opponentUuid]
        if (opponentGui != null && opponentGui.isPlayerReady() && isPlayerReady()) {
            // Both ready
            onOpponentReady()
            opponentGui.onOpponentReady()
        }
    }

    fun onOpponentReady() {
        if (state.compareAndSet(GuiState.WAITING, GuiState.CLOSED) ||
            state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()
            ServiceLocator.server?.execute {
                player.sendMessage(LangService.getText("match_ready_both_ready"))
                cerrarPantalla()
            }
            // Clear ready status from Redis
            clearReadyStatusInRedis()
            // Signal result and remove from map
            pendingResults.remove(player.uuid)?.complete(ReadyResult.BOTH_READY)
        }
    }

    fun onMatchCanceled(reason: String) {
        if (state.compareAndSet(GuiState.WAITING, GuiState.CLOSED) ||
            state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()
            ServiceLocator.server?.execute {
                player.sendMessage(LangService.getText("match_ready_canceled_with_reason", "{reason}" to reason))
                player.playSound(SoundEvents.BLOCK_ANVIL_LAND, 1.0f, 1.0f)
                cerrarPantalla()
            }
            // Clear ready status from Redis
            clearReadyStatusInRedis()
            // Signal result and remove from map
            pendingResults.remove(player.uuid)?.complete(ReadyResult.CANCELED)
        }
    }

    /**
     * Put the player back in the queue once the cancelled match has really let go of them.
     *
     * The opponent-timeout notification races the match's own cancelMatch: re-queueing while the
     * player is still registered in the match was rejected, and re-queueing between cancelMatch's
     * unregister and its removeFromQueue was undone a moment later. Either way the player was told
     * "you are back in the queue" and was not. Wait for the match to release them, then report
     * only what actually happened.
     */
    private suspend fun requeueAfterCancel(seasonName: String) {
        var waitedMs = 0L
        while (ServiceLocator.battleCoordinator.isInMatch(player.uuid) && waitedMs < 10_000L) {
            kotlinx.coroutines.delay(250)
            waitedMs += 250
        }
        kotlinx.coroutines.delay(500)
        val stats = ServiceLocator.formatStatsRepository.find(player.uuid, matchFormat, seasonName)
        val result = ServiceLocator.queueManager.addToQueue(
            playerUuid = player.uuid,
            format = matchFormat,
            stats = stats,
            // This path used to pass no items at all, so a player could get back into the queue carrying
            // potions or a Dynamax Band. Same check as joining from RankedGui / CasualGui.
            bannedItems = com.gashi.cobbleranked.feature.queue.BannedInventory.carried(player, matchFormat),
            isRanked = isRanked
        )
        if (result is com.gashi.cobbleranked.feature.queue.QueueResult.Success) {
            ServiceLocator.server?.execute {
                player.sendMessage(LangService.getText("match_ready_requeued", "{format}" to matchFormat.displayName))
            }
        } else {
            CobbleRankedMod.logger.info("[MatchReadyGui] Re-queue of ${player.name.string} not done: $result")
        }
    }

    /**
     * Called when opponent timed out. If this player was ready, re-queue them.
     */
    fun onMatchCanceledByOpponentTimeout(wasReady: Boolean) {
        if (state.compareAndSet(GuiState.WAITING, GuiState.CLOSED) ||
            state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()
            ServiceLocator.server?.execute {
                player.sendMessage(LangService.getText("match_ready_opponent_timed_out"))
                player.playSound(SoundEvents.BLOCK_ANVIL_LAND, 1.0f, 1.0f)
                cerrarPantalla()

                // If this player was ready, put them back in queue
                if (wasReady) {
                    ServiceLocator.modScope.launch {
                        try {
                            // Validate party before re-queue
                            val party = Cobblemon.storage.getParty(player)
                            val partyList = party.toList()
                            val validationResult = TeamValidator.validate(partyList, matchFormat)
                            if (!validationResult.isValid) {
                                CobbleRankedMod.logger.warn("[MatchReadyGui] Player ${player.name.string} team no longer valid for re-queue: ${validationResult.errors.joinToString { it.reason }}")
                                return@launch
                            }

                            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
                                ?: run {
                                    CobbleRankedMod.logger.warn("[MatchReadyGui] Cannot re-queue: no active season")
                                    return@launch
                                }
                            requeueAfterCancel(seasonName)
                        } catch (e: Exception) {
                            CobbleRankedMod.logger.warn("[MatchReadyGui] Re-queue failed: ${e.message}", e)
                        }
                    }
                }
            }
            // Clear ready status from Redis
            clearReadyStatusInRedis()
            // Signal result and remove from map
            pendingResults.remove(player.uuid)?.complete(ReadyResult.CANCELED)
        }
    }

    /**
     * 2.4.50 · This player pressed «Salir» in the room (AbandonoSala, server thread). The screen closes without the
     * timeout's own penalty and messages: the match's cancel tells both players who left, and AbandonoSala applies the
     * flee penalty once the match is closed.
     */
    fun abandonarDesdeMenu() {
        if (state.compareAndSet(GuiState.WAITING, GuiState.CLOSED) ||
            state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()
            val crossServer = ServiceLocator.crossServerManager
            if (crossServer?.isEnabled == true) {
                crossServer.publishMatchCanceled(player.uuid, opponentUuid, player.name.string, "abandono")
            }
            cerrarPantalla()
            pendingResults.remove(player.uuid)?.complete(ReadyResult.CANCELED)
        }
    }

    /** 2.4.50 · The rival pressed «Salir»: this screen closes; AbandonoSala puts this player back in the queue. */
    fun rivalAbandono(rival: String) {
        if (state.compareAndSet(GuiState.WAITING, GuiState.CLOSED) ||
            state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()
            player.playSound(SoundEvents.BLOCK_ANVIL_LAND, 1.0f, 1.0f)
            cerrarPantalla()
            pendingResults.remove(player.uuid)?.complete(ReadyResult.CANCELED)
        }
    }

    fun isPlayerReady(): Boolean = state.get() == GuiState.READY
    fun isClosed(): Boolean = state.get() == GuiState.CLOSED

    /**
     * Attempt to transition from one state to another.
     * Returns true if transition succeeded, false otherwise.
     */
    private fun tryTransition(from: GuiState, to: GuiState): Boolean {
        val current = state.get()
        if (current == from) {
            return state.compareAndSet(from, to)
        }
        return false
    }

    /**
     * Clear ready status from Redis.
     * Called when GUI is closed by any means.
     */
    private fun clearReadyStatusInRedis() {
        val crossServer = ServiceLocator.crossServerManager ?: return
        if (!crossServer.isEnabled) return

        ServiceLocator.modScope.launch {
            try {
                val redis = crossServer.getRedisManager()
                if (redis != null) {
                    redis.delete("match_ready:${player.uuid}")
                    CobbleRankedMod.debugMatchmaking("[MatchReadyGui] Cleared ready status from Redis for ${player.uuid}")
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("Failed to clear ready status from Redis: ${e.message}")
            }
        }
    }

    private fun cleanup() {
        timerJob?.cancel()
        activeGuis.remove(player.uuid)
        // Clear restriction
        com.gashi.cobbleranked.feature.restriction.RestrictionService.clear(player.uuid)
        // Clear ready status from Redis
        clearReadyStatusInRedis()
    }

    /**
     * Open the GUI for the player.
     */
    /** 2.4.46 · x3 fallback: the mod could not show the step screen, so the chest opens instead. */
    internal fun abrirCofre() { enMenu = false; open(player) }

    fun open() {
        // Restart timer if not already running and not closed
        val job = timerJob
        if ((job == null || !job.isActive) && !isClosed() && secondsRemaining > 0) {
            startTimer()
        }
        if (com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.usarPantallas(player)) {
            enMenu = true
            com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.listo(player, this, true)
            return
        }
        open(player)
    }

    companion object {
        private val activeGuis = ConcurrentHashMap<UUID, MatchReadyGui>()
        private val pendingResults = ConcurrentHashMap<UUID, CompletableDeferred<ReadyResult>>()

        fun getGui(playerUuid: UUID): MatchReadyGui? = activeGuis[playerUuid]
        fun removeGui(playerUuid: UUID) = activeGuis.remove(playerUuid)

        /**
         * Create a CompletableDeferred to wait for the ready result.
         * Returns the deferred that will complete when the player readies, times out, or is canceled.
         */
        /** 2.4.18 · Players whose pending ready result was cancelled by their disconnect (telemetry only). */
        private val leftWhileReady = java.util.concurrent.ConcurrentHashMap.newKeySet<UUID>()

        /** True if [playerUuid]'s ready screen was closed by their disconnect; the mark is removed. */
        fun takeLeft(playerUuid: UUID): Boolean = leftWhileReady.remove(playerUuid)

        fun createResultDeferred(playerUuid: UUID): CompletableDeferred<ReadyResult> {
            leftWhileReady.remove(playerUuid)
            val deferred = CompletableDeferred<ReadyResult>()
            pendingResults[playerUuid] = deferred
            return deferred
        }

        /**
         * Clean up a pending result (e.g., on disconnect).
         * Also notifies the opponent immediately so they don't have to wait for timeout.
         */
        fun cleanupResult(playerUuid: UUID) {
            // Clear ready status from Redis
            val crossServer = ServiceLocator.crossServerManager
            if (crossServer?.isEnabled == true) {
                ServiceLocator.modScope.launch {
                    try {
                        val redis = crossServer.getRedisManager()
                        if (redis != null) {
                            redis.delete("match_ready:$playerUuid")
                            CobbleRankedMod.debugMatchmaking("[cleanupResult] Cleared ready status from Redis for $playerUuid")
                        }
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("Failed to clear ready status from Redis: ${e.message}")
                    }
                }
            }

            // 2.4.18 · Marked before the result completes, so the waiting PrepareHandler always sees it.
            val pending = pendingResults.remove(playerUuid)
            if (pending != null && com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.capturingGen() != null) {
                leftWhileReady.add(playerUuid)
            }
            pending?.complete(ReadyResult.CANCELED)
            val gui = activeGuis.remove(playerUuid)
            if (gui != null && !gui.isClosed()) {
                // Notify opponent immediately (prevents 17+ second wait)
                val opponentGui = activeGuis[gui.opponentUuid]
                if (opponentGui != null && !opponentGui.isClosed()) {
                    val opponentWasReady = opponentGui.isPlayerReady()
                    opponentGui.onMatchCanceledByOpponentTimeout(opponentWasReady)
                }
            }
        }
    }

    enum class ReadyResult {
        BOTH_READY,
        TIMEOUT,
        CANCELED
    }
}
