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
        val tieBreakSystem: com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem,
        // Presupuesto inicial por jugador: tope para que los incrementos no inflen el reloj (audit #9).
        val totalSeconds: Int = 0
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

        val config = PlayerTimerConfig(matchId, incrementSeconds, playerUuids, tieBreakSystem, totalSeconds)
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
        // FIX (audit #9): IDEMPOTENTE. El incremento solo se cobra si este jugador tenia realmente un
        // countdown vivo (lo pone onTurnStart, una vez por turno). Antes se sumaba en cada llamada, y
        // TurnTimerService.cancelTimer invoca esto SIEMPRE — incluido desde startTimer:54, que llama a
        // cancelTimer como primera linea. Resultado: 2-3 incrementos por turno en vez de 1, el reloj de
        // jugador se auto-inflaba (~+35s netos por turno con los defaults) y NUNCA llegaba a 0, asi que
        // el anti-stall no disparaba jamas y las partidas se estiraban hasta el limite de 15 min.
        val hadLiveCountdown = activeCountdowns[battleId]?.remove(playerUuid)?.also { it.cancel() } != null
        if (!hadLiveCountdown) return

        // Add increment time (capado al presupuesto inicial: el reloj nunca debe crecer por encima
        // de lo que se reparte al empezar).
        val config = battleConfig[battleId] ?: return
        if (config.incrementSeconds > 0) {
            val timeMap = remainingTime[battleId] ?: return
            val capMs = config.totalSeconds * 1000L
            timeMap.compute(playerUuid) { _, current ->
                ((current ?: 0) + config.incrementSeconds * 1000L).coerceAtMost(capMs)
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
        // Thresholds already announced. Without this the `when` below re-fired EVERY second for the
        // whole last minute of the budget — up to 60 world.playSound broadcasts per player per
        // battle instead of 3, each one walking the world's player list. BattleTimerService already
        // gated its warnings this way; this countdown never did.
        val playedWarnings = mutableSetOf<Int>()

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

                // Warning sounds at thresholds — edge-triggered, once per crossing.
                val threshold = when {
                    secondsLeft <= 10 -> 10
                    secondsLeft <= 30 -> 30
                    secondsLeft <= 60 -> 60
                    else -> null
                }
                // Re-arm any threshold the clock climbed back above: the per-turn increment can
                // refund time, and crossing 60 again should warn again — just not every second.
                playedWarnings.removeAll { secondsLeft > it }
                if (threshold != null && playedWarnings.add(threshold)) {
                    val soundConfig = ServiceLocator.config.sounds.battle
                    SoundUtil.playSound(
                        player,
                        when (threshold) {
                            10 -> soundConfig.battleTime10s
                            30 -> soundConfig.battleTime30s
                            else -> soundConfig.battleTime60s
                        }
                    )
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

            // Decide the outcome. TIME (the ranked default) simply makes the player who ran out of
            // their budget lose, decisively. HEALTH is a fallback that ranks by alive Pokémon then
            // HP% and can be a genuine draw — mirroring BattleTimerService.onTimeout so the same
            // stall/tie exploit cannot resurface when a server configures HEALTH.
            val winnerUuid: UUID?
            val loserUuid: UUID?
            when (config.tieBreakSystem) {
                com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem.TIME -> {
                    winnerUuid = otherPlayer
                    loserUuid = timedOutPlayer
                }
                com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem.HEALTH -> {
                    // alive-count first, then HP%, then a true draw within epsilon. Uses
                    // BattlePokemon.health for both alive test and numerator. Triple = (uuid, alive, hp%).
                    val standings = config.playerUuids.mapNotNull { uuid ->
                        val actor = battle.actors.find { it.uuid == uuid } ?: return@mapNotNull null
                        val alive = actor.pokemonList.count { it.health > 0 }
                        val maxHp = actor.pokemonList.sumOf { it.effectedPokemon.maxHealth }
                        val curHp = actor.pokemonList.sumOf { it.health }
                        Triple(uuid, alive, if (maxHp > 0) curHp.toDouble() / maxHp else 0.0)
                    }
                    if (standings.size < 2) {
                        winnerUuid = otherPlayer
                        loserUuid = timedOutPlayer
                    } else {
                        val sorted = standings.sortedWith(
                            compareByDescending<Triple<UUID, Int, Double>> { it.second }.thenByDescending { it.third }
                        )
                        val top = sorted[0]
                        val second = sorted[1]
                        if (top.second == second.second && kotlin.math.abs(top.third - second.third) < 1e-6) {
                            winnerUuid = null
                            loserUuid = null
                        } else {
                            winnerUuid = top.first
                            loserUuid = second.first
                        }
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
                    winnerUuids = winnerUuid?.let { listOf(it) } ?: emptyList(),
                    loserUuids = loserUuid?.let { listOf(it) } ?: emptyList(),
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
