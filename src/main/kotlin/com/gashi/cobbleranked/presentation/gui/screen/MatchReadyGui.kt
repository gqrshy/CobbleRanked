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

private enum class GuiState {
    WAITING,
    READY,
    CLOSED
}

class MatchReadyGui(
    private val player: ServerPlayerEntity,
    internal val opponentUuid: UUID,
    private val timeoutSeconds: Int = 17,
    private val matchFormat: BattleFormat = BattleFormat.SINGLES,
    private val isRanked: Boolean = true,
    private val targetServer: String? = null
) : SimpleGui(LangService.getColored("match_ready_title"), GuiConfigLoader.getReadyGuiConfig().rows) {

    private val guiConfig get() = GuiConfigLoader.getReadyGuiConfig()
    private val state = AtomicReference(GuiState.WAITING)
    private var secondsRemaining = timeoutSeconds
    private var timerJob: Job? = null
    private var hasNotifiedOpponentReady = false

    init {
        activeGuis[player.uuid] = this
        com.gashi.cobbleranked.feature.restriction.RestrictionService.setLevel(player.uuid, com.gashi.cobbleranked.feature.restriction.RestrictionLevel.READY_CHECK)
        loadItems()
        startTimer()
    }

    override fun canPlayerClose(player: ServerPlayerEntity): Boolean = isClosed()

    private fun loadItems() {
        clearItems()
        updateTimerDisplay()

        val readyButton = if (isPlayerReady()) {
            createGuiItem(guiConfig.readyButton.readyMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, LangService.getText(guiConfig.readyButton.readyDisplayname))
                set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, guiConfig.readyButton.readyEnchantGlint)
            }
        } else {
            createGuiItem(guiConfig.readyButton.notReadyMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, LangService.getText(guiConfig.readyButton.notReadyDisplayname))
            }
        }

        setItem(guiConfig.readyButtonSlot, readyButton) {
            if (!isPlayerReady() && !isClosed()) {
                handleReadyClick()
            }
        }
    }

    private fun updateTimerDisplay() {
        val timerSlots = guiConfig.timerSlots
        val elapsed = (timerSlots.size - secondsRemaining).coerceIn(0, timerSlots.size)

        timerSlots.forEachIndexed { index, slot ->
            val item = if (index < elapsed) {
                createGuiItem(guiConfig.timer.expiredMaterial, customModelData = null).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal(" "))
                }
            } else {
                createGuiItem(guiConfig.timer.activeMaterial, customModelData = null).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal(" "))
                }
            }
            setItem(slot, item)
        }
    }

    private fun handleReadyClick() {
        if (!tryTransition(GuiState.WAITING, GuiState.READY)) {
            return
        }

        SoundUtil.playMatchAccept(player)
        loadItems()

        CobbleRankedMod.debugGui("[MatchReadyGui] ${player.name.string} clicked Ready, targetServer=$targetServer")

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

                        val opponentGui = activeGuis[opponentUuid]
                        if (opponentGui != null && opponentGui.isPlayerReady() && !hasNotifiedOpponentReady) {
                            hasNotifiedOpponentReady = true
                            SoundUtil.playOpponentReady(player)
                        }

                        val progress = (timeoutSeconds - secondsRemaining).toFloat() / timeoutSeconds.toFloat()
                        val volume = 0.7f + (progress * 0.6f)
                        val pitch = 0.7f + (progress * 0.6f)
                        val soundEntry = ServiceLocator.config.sounds.queue.readyCountdown
                        SoundUtil.playSound(player, soundEntry.copy(volume = volume, pitch = pitch))
                    }
                }

                if (secondsRemaining <= 0 && !isPlayerReady()) {
                    handleTimeout()
                }
            }

            // If ready but opponent's cancel/timeout never arrives (Redis loss/crash), force-close after grace.
            if (isPlayerReady() && !isClosed()) {
                delay(5000)
                if (!isClosed()) {
                    handleReadyPlayerFallbackTimeout()
                }
            }
        }
    }

    private fun handleReadyPlayerFallbackTimeout() {
        if (state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()
            ServiceLocator.server?.execute {
                player.sendMessage(LangService.getText("match_ready_opponent_timed_out"))
                player.playSound(SoundEvents.BLOCK_ANVIL_LAND, 1.0f, 1.0f)
                player.closeHandledScreen()

                ServiceLocator.modScope.launch {
                    try {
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
                        val stats = ServiceLocator.formatStatsRepository.find(player.uuid, matchFormat, seasonName)
                        ServiceLocator.queueManager?.addToQueue(
                            playerUuid = player.uuid,
                            format = matchFormat,
                            stats = stats,
                            isRanked = isRanked
                        )
                        ServiceLocator.server?.execute {
                            player.sendMessage(LangService.getText("match_ready_requeued", "{format}" to matchFormat.displayName))
                        }
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("[MatchReadyGui] Re-queue failed for ${player.name.string}: ${e.message}")
                    }
                }
            }
            clearReadyStatusInRedis()
            pendingResults.remove(player.uuid)?.complete(ReadyResult.CANCELED)
        }
    }

    private fun handleTimeout() {
        if (state.compareAndSet(GuiState.WAITING, GuiState.CLOSED) ||
            state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()

            if (isRanked && !isPlayerReady()) {
                ServiceLocator.modScope.launch {
                    try {
                        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return@launch
                        val formatStatsRepository = ServiceLocator.formatStatsRepository
                        val stats = formatStatsRepository.find(player.uuid, matchFormat, seasonName)
                            ?: FormatStats(player.uuid, matchFormat, seasonName)
                        val newFleeCount = stats.fleeCount + 1
                        formatStatsRepository.save(stats.copy(fleeCount = newFleeCount))

                        val penaltyConfig = ServiceLocator.config.battle.competitive.fleePenalty
                        if (penaltyConfig.enabled) {
                            val penaltyMinutes = penaltyConfig.getPenaltyMinutes(newFleeCount)
                            if (penaltyMinutes > 0) {
                                val penaltySeconds = penaltyMinutes * 60L
                                ServiceLocator.queueManager?.addFleePenalty(player.uuid, penaltySeconds)
                            }
                        }
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("[MatchReadyGui] Failed to apply flee penalty for ${player.name.string}: ${e.message}")
                    }
                }
            }

            clearReadyStatusInRedis()

            val crossServer = ServiceLocator.crossServerManager
            if (crossServer?.isEnabled == true) {
                crossServer.publishMatchCanceled(player.uuid, opponentUuid, player.name.string, "timeout")
            }

            ServiceLocator.server?.execute {
                player.sendMessage(LangService.getText("match_ready_timed_out"))
                player.playSound(SoundEvents.BLOCK_ANVIL_LAND, 1.0f, 1.0f)
                player.closeHandledScreen()

                val opponentGui = activeGuis[opponentUuid]
                if (opponentGui != null) {
                    val opponentWasReady = opponentGui.isPlayerReady()
                    opponentGui.onMatchCanceledByOpponentTimeout(opponentWasReady)
                }
            }

            pendingResults.remove(player.uuid)?.complete(ReadyResult.TIMEOUT)
        }
    }

    private fun checkBothReady() {
        val opponentGui = activeGuis[opponentUuid]
        if (opponentGui != null && opponentGui.isPlayerReady() && isPlayerReady()) {
            onOpponentReady()
            opponentGui.onOpponentReady()
        }
    }

    fun onOpponentReady() {
        if (state.compareAndSet(GuiState.WAITING, GuiState.CLOSED) ||
            state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()
            player.sendMessage(LangService.getText("match_ready_both_ready"))
            player.closeHandledScreen()
            clearReadyStatusInRedis()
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
                player.closeHandledScreen()
            }
            clearReadyStatusInRedis()
            pendingResults.remove(player.uuid)?.complete(ReadyResult.CANCELED)
        }
    }

    fun onMatchCanceledByOpponentTimeout(wasReady: Boolean) {
        if (state.compareAndSet(GuiState.WAITING, GuiState.CLOSED) ||
            state.compareAndSet(GuiState.READY, GuiState.CLOSED)) {
            cleanup()
            ServiceLocator.server?.execute {
                player.sendMessage(LangService.getText("match_ready_opponent_timed_out"))
                player.playSound(SoundEvents.BLOCK_ANVIL_LAND, 1.0f, 1.0f)
                player.closeHandledScreen()

                if (wasReady) {
                    ServiceLocator.modScope.launch {
                        try {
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
                            val stats = ServiceLocator.formatStatsRepository.find(player.uuid, matchFormat, seasonName)
                            ServiceLocator.queueManager?.addToQueue(
                                playerUuid = player.uuid,
                                format = matchFormat,
                                stats = stats,
                                isRanked = isRanked
                            )
                            ServiceLocator.server?.execute {
                                player.sendMessage(LangService.getText("match_ready_requeued", "{format}" to matchFormat.displayName))
                            }
                        } catch (e: Exception) {
                            CobbleRankedMod.logger.error("[MatchReadyGui] Re-queue failed for ${player.name.string}: ${e.message}")
                        }
                    }
                }
            }
            clearReadyStatusInRedis()
            pendingResults.remove(player.uuid)?.complete(ReadyResult.CANCELED)
        }
    }

    fun isPlayerReady(): Boolean = state.get() == GuiState.READY
    fun isClosed(): Boolean = state.get() == GuiState.CLOSED

    private fun tryTransition(from: GuiState, to: GuiState): Boolean {
        val current = state.get()
        if (current == from) {
            return state.compareAndSet(from, to)
        }
        return false
    }

    private fun forceClose() {
        state.set(GuiState.CLOSED)
    }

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
        com.gashi.cobbleranked.feature.restriction.RestrictionService.clear(player.uuid)
        clearReadyStatusInRedis()
    }

    fun open() {
        val job = timerJob
        if ((job == null || !job.isActive) && !isClosed() && secondsRemaining > 0) {
            startTimer()
        }
        open(player)
    }

    companion object {
        private val activeGuis = ConcurrentHashMap<UUID, MatchReadyGui>()
        private val pendingResults = ConcurrentHashMap<UUID, CompletableDeferred<ReadyResult>>()

        fun getGui(playerUuid: UUID): MatchReadyGui? = activeGuis[playerUuid]
        fun removeGui(playerUuid: UUID) = activeGuis.remove(playerUuid)

        fun createResultDeferred(playerUuid: UUID): CompletableDeferred<ReadyResult> {
            val deferred = CompletableDeferred<ReadyResult>()
            pendingResults[playerUuid] = deferred
            return deferred
        }

        fun cleanupResult(playerUuid: UUID) {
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

            pendingResults.remove(playerUuid)?.complete(ReadyResult.CANCELED)
            val gui = activeGuis.remove(playerUuid)
            if (gui != null && !gui.isClosed()) {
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
