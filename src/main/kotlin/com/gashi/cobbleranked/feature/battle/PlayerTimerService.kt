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

object PlayerTimerService {
    private val logger = LoggerFactory.getLogger("CobbleRanked-PlayerTimer")
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val remainingTime = ConcurrentHashMap<UUID, MutableMap<UUID, Long>>()
    private val battleConfig = ConcurrentHashMap<UUID, PlayerTimerConfig>()
    private val activeCountdowns = ConcurrentHashMap<UUID, MutableMap<UUID, Job>>()

    data class PlayerTimerConfig(
        val matchId: UUID,
        val incrementSeconds: Int,
        val playerUuids: List<UUID>,
        val tieBreakSystem: com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem
    )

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

    fun onTurnStart(battleId: UUID, playerUuid: UUID) {
        val config = battleConfig[battleId] ?: return

        activeCountdowns[battleId]?.remove(playerUuid)?.cancel()

        val job = timerScope.launch {
            runPlayerCountdown(battleId, config, playerUuid)
        }
        activeCountdowns.computeIfAbsent(battleId) { ConcurrentHashMap() }[playerUuid] = job
    }

    fun onTurnEnd(battleId: UUID, playerUuid: UUID) {
        activeCountdowns[battleId]?.remove(playerUuid)?.cancel()

        val config = battleConfig[battleId] ?: return
        if (config.incrementSeconds > 0) {
            val timeMap = remainingTime[battleId] ?: return
            timeMap.compute(playerUuid) { _, current ->
                (current ?: 0) + config.incrementSeconds * 1000L
            }
        }
    }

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

    fun getRemainingSeconds(battleId: UUID, playerUuid: UUID): Int {
        val ms = remainingTime[battleId]?.get(playerUuid) ?: return 0
        return (ms / 1000).toInt().coerceAtLeast(0)
    }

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
        // One-shot warning sounds: the timer stays under a threshold for its whole remainder.
        var warned60 = false
        var warned30 = false
        var warned10 = false

        while (true) {
            val timeMap = remainingTime[battleId] ?: break
            val currentMs = timeMap[playerUuid] ?: break

            if (currentMs <= 0) {
                onPlayerTimeout(battleId, config, playerUuid, otherUuid)
                break
            }

            val secondsLeft = (currentMs / 1000).toInt()
            val otherSecondsLeft = ((timeMap[otherUuid] ?: 0) / 1000).toInt()

            val player = getOnlinePlayer(playerUuid)
            if (player != null) {
                val text = formatTimerDisplay(playerUuid, secondsLeft, otherSecondsLeft)

                if (!TurnTimerService.isSendingActionBar(battleId, playerUuid)) {
                    player.sendMessage(text, true)
                }

                val soundConfig = ServiceLocator.config.sounds.battle
                when {
                    secondsLeft <= 10 && !warned10 -> { warned10 = true; SoundUtil.playSound(player, soundConfig.battleTime10s) }
                    secondsLeft in 11..30 && !warned30 -> { warned30 = true; SoundUtil.playSound(player, soundConfig.battleTime30s) }
                    secondsLeft in 31..60 && !warned60 -> { warned60 = true; SoundUtil.playSound(player, soundConfig.battleTime60s) }
                }
            }

            delay(1000L)

            timeMap.computeIfPresent(playerUuid) { _, v -> v - 1000L }
        }
    }

    private fun formatTimerDisplay(currentPlayer: UUID, myTime: Int, opponentTime: Int): Text {
        return LangService.getText("player_timer_actionbar_segment",
            "{my_time}" to formatTime(myTime),
            "{opp_time}" to formatTime(opponentTime))
    }

    private fun formatTime(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        return when {
            seconds <= 10 -> "<#FF5555>${m}:${s.toString().padStart(2, '0')}"
            seconds <= 30 -> "<#FFAA00>${m}:${s.toString().padStart(2, '0')}"
            else -> "<#7CFC8E>${m}:${s.toString().padStart(2, '0')}"
        }
    }

    private fun onPlayerTimeout(
        battleId: UUID,
        config: PlayerTimerConfig,
        timedOutPlayer: UUID,
        otherPlayer: UUID
    ) {
        ServiceLocator.server?.execute {
            val battle = BattleRegistry.getBattle(battleId)
            if (battle == null) {
                logger.warn("[PlayerTimer] Battle $battleId no longer exists on timeout")
                return@execute
            }

            val timedOutName = getPlayerName(timedOutPlayer)
            logger.info("[PlayerTimer] Player $timedOutName ran out of time in battle $battleId")

            config.playerUuids.forEach { uuid ->
                getOnlinePlayer(uuid)?.sendMessage(
                    LangService.getText("battle_player_timeout", "{player}" to timedOutName),
                    false
                )
            }

            val (winnerUuid, loserUuid) = when (config.tieBreakSystem) {
                com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem.TIME -> {
                    otherPlayer to timedOutPlayer
                }
                com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem.HEALTH -> {
                    val hpPercentages = config.playerUuids.mapNotNull { uuid ->
                        val actor = battle.actors.find { it.uuid == uuid }
                        if (actor == null) return@mapNotNull null
                        val totalMaxHp = actor.pokemonList.sumOf { it.effectedPokemon.maxHealth }
                        val totalCurrentHp = actor.pokemonList.sumOf { it.effectedPokemon.currentHealth }
                        uuid to if (totalMaxHp > 0) totalCurrentHp.toDouble() / totalMaxHp else 0.0
                    }
                    val sorted = hpPercentages.sortedByDescending { it.second }
                    if (hpPercentages.size < 2 || sorted[0].second == sorted[1].second) {
                        // Equal HP: fall back to TIME rule — the player who ran out of time loses.
                        otherPlayer to timedOutPlayer
                    } else {
                        sorted[0].first to sorted[1].first
                    }
                }
            }

            val hpRemaining = mutableMapOf<UUID, Int>()
            val ownFainted = mutableMapOf<UUID, Int>()
            for (actor in battle.actors) {
                val uuid = actor.uuid
                hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
                ownFainted[uuid] = actor.pokemonList.count { it.health <= 0 }
            }
            val totalFainted = ownFainted.values.sum()
            val faintedCounts = ownFainted.mapValues { totalFainted - it.value }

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

    fun isActive(battleId: UUID): Boolean = battleConfig.containsKey(battleId)
}
