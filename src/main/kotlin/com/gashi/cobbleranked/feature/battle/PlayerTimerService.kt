package com.gashi.cobbleranked.feature.battle

import com.cobblemon.mod.common.battles.BattleRegistry
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.*
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-player cumulative timer (Showdown/Chess-style).
 * Each player has a total time budget that counts down during their turn.
 * After each move, increment seconds are added back.
 * When a player's time runs out, they lose.
 */
object PlayerTimerService {
    private val logger = LoggerFactory.getLogger("CobbleRanked-PlayerTimer")
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Per-battle, per-player remaining time in milliseconds
    private val remainingTime = ConcurrentHashMap<UUID, MutableMap<UUID, Long>>()
    // Per-battle config
    private val battleConfig = ConcurrentHashMap<UUID, PlayerTimerConfig>()
    // Per-battle, per-player countdown jobs
    private val activeCountdowns = ConcurrentHashMap<UUID, MutableMap<UUID, Job>>()

    data class PlayerTimerConfig(
        val matchId: UUID,
        val incrementSeconds: Int,
        val playerUuids: List<UUID>,
        val tieBreakSystem: com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem
    )

    /**
     * Initialize player timers for a battle.
     * @param battleId Cobblemon battle UUID
     * @param matchId CobbleRanked match UUID
     * @param playerUuids Both player UUIDs
     * @param totalSeconds Per-player total time in seconds
     * @param incrementSeconds Time added after each move
     * @param tieBreakSystem How to determine winner on timeout
     */
    fun startTimer(
        battleId: UUID,
        matchId: UUID,
        playerUuids: List<UUID>,
        totalSeconds: Int,
        incrementSeconds: Int,
        tieBreakSystem: com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem
    ) {
        stopTimer(battleId)

        val config = PlayerTimerConfig(matchId, incrementSeconds, playerUuids, tieBreakSystem)
        battleConfig[battleId] = config

        val timeMap = ConcurrentHashMap<UUID, Long>()
        playerUuids.forEach { uuid ->
            timeMap[uuid] = totalSeconds * 1000L
        }
        remainingTime[battleId] = timeMap

        logger.info("[PlayerTimer] Started player timers for battle $battleId: ${totalSeconds}s per player, +${incrementSeconds}s increment")
    }

    /**
     * Called when a player's turn starts. Begins countdown for that player.
     */
    fun onTurnStart(battleId: UUID, playerUuid: UUID) {
        val config = battleConfig[battleId] ?: return

        // Cancel existing countdown for this player
        activeCountdowns[battleId]?.remove(playerUuid)?.cancel()

        val job = timerScope.launch {
            runPlayerCountdown(battleId, config, playerUuid)
        }
        activeCountdowns.computeIfAbsent(battleId) { ConcurrentHashMap() }[playerUuid] = job
    }

    /**
     * Called when a player makes their move. Stops countdown and adds increment.
     */
    fun onTurnEnd(battleId: UUID, playerUuid: UUID) {
        // Cancel countdown
        activeCountdowns[battleId]?.remove(playerUuid)?.cancel()

        // Add increment time
        val config = battleConfig[battleId] ?: return
        if (config.incrementSeconds > 0) {
            val timeMap = remainingTime[battleId] ?: return
            timeMap.compute(playerUuid) { _, current ->
                (current ?: 0) + config.incrementSeconds * 1000L
            }
        }
    }

    /**
     * Stop all timers for a battle.
     */
    fun stopTimer(battleId: UUID) {
        activeCountdowns.remove(battleId)?.values?.forEach { it.cancel() }
        remainingTime.remove(battleId)
        battleConfig.remove(battleId)
    }

    fun shutdown() {
        timerScope.cancel()
        activeCountdowns.clear()
        remainingTime.clear()
        battleConfig.clear()
    }

    /**
     * Get remaining time for a player in seconds.
     */
    fun getRemainingSeconds(battleId: UUID, playerUuid: UUID): Int {
        val ms = remainingTime[battleId]?.get(playerUuid) ?: return 0
        return (ms / 1000).toInt().coerceAtLeast(0)
    }

    /**
     * Get the other player's UUID in a battle (for combined display).
     */
    fun getOtherPlayerUuid(battleId: UUID, playerUuid: UUID): UUID? {
        val config = battleConfig[battleId] ?: return null
        return config.playerUuids.firstOrNull { it != playerUuid }
    }

    private suspend fun runPlayerCountdown(
        battleId: UUID,
        config: PlayerTimerConfig,
        playerUuid: UUID
    ) {
        val otherUuid = config.playerUuids.first { it != playerUuid }

        while (true) {
            val timeMap = remainingTime[battleId] ?: break
            val currentMs = timeMap[playerUuid] ?: break

            if (currentMs <= 0) {
                // Time's up
                onPlayerTimeout(battleId, config, playerUuid, otherUuid)
                break
            }

            // Display actionbar
            val secondsLeft = (currentMs / 1000).toInt()
            val otherSecondsLeft = ((timeMap[otherUuid] ?: 0) / 1000).toInt()

            val player = getOnlinePlayer(playerUuid)
            if (player != null) {
                val text = formatTimerDisplay(playerUuid, secondsLeft, otherSecondsLeft)

                // Suppress action bar when turn timer is showing (turn timer includes player time in combined display)
                if (!TurnTimerService.isSendingActionBar(battleId, playerUuid)) {
                    player.sendMessage(text, true)
                }

                // Warning sounds at thresholds
                val soundConfig = ServiceLocator.config.sounds.battle
                when {
                    secondsLeft <= 10 -> SoundUtil.playSound(player, soundConfig.battleTime10s)
                    secondsLeft <= 30 -> SoundUtil.playSound(player, soundConfig.battleTime30s)
                    secondsLeft <= 60 -> SoundUtil.playSound(player, soundConfig.battleTime60s)
                }
            }

            delay(1000L)

            // Decrement
            timeMap.computeIfPresent(playerUuid) { _, v -> v - 1000L }
        }
    }

    private fun formatTimerDisplay(currentPlayer: UUID, myTime: Int, opponentTime: Int): Text {
        val myFormatted = formatTime(myTime)
        val opponentFormatted = formatTime(opponentTime)
        return Text.literal("§f⏱ §a$myFormatted §7| §c$opponentFormatted")
    }

    private fun formatTime(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        return when {
            seconds <= 10 -> "§c${m}:${s.toString().padStart(2, '0')}"
            seconds <= 30 -> "§6${m}:${s.toString().padStart(2, '0')}"
            else -> "§a${m}:${s.toString().padStart(2, '0')}"
        }
    }

    private fun onPlayerTimeout(
        battleId: UUID,
        config: PlayerTimerConfig,
        timedOutPlayer: UUID,
        otherPlayer: UUID
    ) {
        ServiceLocator.server?.execute {
            // Check battle still exists
            val battle = BattleRegistry.getBattle(battleId)
            if (battle == null) {
                logger.warn("[PlayerTimer] Battle $battleId no longer exists on timeout")
                return@execute
            }

            val timedOutName = getPlayerName(timedOutPlayer)
            logger.info("[PlayerTimer] Player $timedOutName ran out of time in battle $battleId")

            // Notify players
            config.playerUuids.forEach { uuid ->
                getOnlinePlayer(uuid)?.sendMessage(
                    LangService.getText("battle_player_timeout", "{player}" to timedOutName),
                    false
                )
            }

            val (winnerUuid, loserUuid) = when (config.tieBreakSystem) {
                com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem.TIME -> {
                    // Time-based: player who ran out loses
                    otherPlayer to timedOutPlayer
                }
                com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem.HEALTH -> {
                    // HP-based: compare remaining HP
                    val hpPercentages = config.playerUuids.mapNotNull { uuid ->
                        val actor = battle.actors.find { it.uuid == uuid }
                        if (actor == null) return@mapNotNull null
                        val totalMaxHp = actor.pokemonList.sumOf { it.effectedPokemon.maxHealth }
                        val totalCurrentHp = actor.pokemonList.sumOf { it.effectedPokemon.currentHealth }
                        uuid to if (totalMaxHp > 0) totalCurrentHp.toDouble() / totalMaxHp else 0.0
                    }
                    if (hpPercentages.size < 2) {
                        otherPlayer to timedOutPlayer
                    } else {
                        val sorted = hpPercentages.sortedByDescending { it.second }
                        sorted[0].first to sorted[1].first
                    }
                }
            }

            // Capture actual HP and fainted counts from battle actors
            val hpRemaining = mutableMapOf<UUID, Int>()
            val faintedCounts = mutableMapOf<UUID, Int>()
            for (actor in battle.actors) {
                val uuid = actor.uuid
                hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
                faintedCounts[uuid] = actor.pokemonList.count { it.health <= 0 }
            }

            ServiceLocator.battleCoordinator.endMatch(
                config.matchId,
                MatchResult(
                    winnerUuids = listOf(winnerUuid),
                    loserUuids = listOf(loserUuid),
                    reason = EndReason.TIMEOUT,
                    faintedCounts = faintedCounts,
                    hpRemaining = hpRemaining
                )
            )
        }
    }

    private fun getOnlinePlayer(uuid: UUID): ServerPlayerEntity? {
        return ServiceLocator.server?.playerManager?.getPlayer(uuid)
    }

    private fun getPlayerName(uuid: UUID): String {
        return getOnlinePlayer(uuid)?.name?.string ?: "Player_${uuid.toString().take(8)}"
    }

    /**
     * Check if player timers are active for a battle.
     */
    fun isActive(battleId: UUID): Boolean = battleConfig.containsKey(battleId)
}
