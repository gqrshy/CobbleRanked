package com.gashi.cobbleranked.feature.battle

import com.cobblemon.mod.common.battles.BattleRegistry
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.*
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Overall battle timer that enforces match duration limits.
 * Starts when a ranked battle begins and auto-ends the match when time expires.
 * Uses configurable warning thresholds and sounds from battle config.
 */
object BattleTimerService {
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val activeTimers = ConcurrentHashMap<UUID, Job>()
    private val remainingSeconds = ConcurrentHashMap<UUID, Int>()

    private val soundConfig get() = ServiceLocator.config.sounds.battle
    private val warningSeconds get() = ServiceLocator.config.battle.timers.battleTimeWarningSeconds

    /**
     * Start a battle timer.
     * @param battleId The Cobblemon battle UUID
     * @param matchId The CobbleRanked match UUID (used for endMatch)
     * @param playerUuids UUIDs of both players
     * @param totalSeconds Total battle duration in seconds
     */
    fun startTimer(battleId: UUID, matchId: UUID, playerUuids: List<UUID>, totalSeconds: Int) {
        stopTimer(battleId)

        remainingSeconds[battleId] = totalSeconds

        val job = timerScope.launch {
            runBattleCountdown(battleId, matchId, playerUuids, totalSeconds)
        }
        activeTimers[battleId] = job
    }

    /**
     * Stop and clean up a battle timer.
     */
    fun stopTimer(battleId: UUID) {
        activeTimers.remove(battleId)?.cancel()
        remainingSeconds.remove(battleId)
    }

    /**
     * Clean up all timers for a battle (alias for stopTimer, matches TurnTimerService pattern).
     */
    fun cleanupBattle(battleId: UUID) = stopTimer(battleId)

    fun shutdown() {
        timerScope.cancel()
        activeTimers.clear()
        remainingSeconds.clear()
    }

    /**
     * Get remaining seconds for a battle. Returns 0 if no timer is active.
     */
    fun getRemainingSeconds(battleId: UUID): Int = remainingSeconds[battleId] ?: 0

    private suspend fun runBattleCountdown(
        battleId: UUID,
        matchId: UUID,
        playerUuids: List<UUID>,
        totalSeconds: Int
    ) {
        val warningThresholds = warningSeconds.sortedDescending().toMutableList()
        val playedWarnings = mutableSetOf<Int>()

        for (secondsRemaining in totalSeconds downTo 1) {
            remainingSeconds[battleId] = secondsRemaining

            val players = getOnlinePlayers(playerUuids)
            if (players.isEmpty()) return

            // Check if battle still exists
            if (BattleRegistry.getBattle(battleId) == null) return

            // Play warning sounds and show announcements at configured thresholds
            for (threshold in warningThresholds) {
                if (secondsRemaining == threshold && threshold !in playedWarnings) {
                    playedWarnings.add(threshold)
                    val sound = when {
                        threshold <= 10 -> soundConfig.battleTime10s
                        threshold <= 30 -> soundConfig.battleTime30s
                        threshold <= 60 -> soundConfig.battleTime60s
                        else -> soundConfig.battleTime60s
                    }
                    players.forEach { player ->
                        SoundUtil.playSound(player, sound)
                        player.sendMessage(
                            LangService.getText(
                                "battle_time_remaining_announcement",
                                "{timer_minutes}" to (threshold / 60).coerceAtLeast(1).toString()
                            )
                        )
                    }
                }
            }

            // Actionbar display for last 60 seconds
            if (secondsRemaining <= 60) {
                val text = if (secondsRemaining <= 30) {
                    // Critical: play sound every second in last 10s
                    if (secondsRemaining <= 10) {
                        players.forEach { SoundUtil.playSound(it, soundConfig.battleTime10s) }
                    }
                    LangService.getText("battle_timer_critical", "{timer_seconds}" to secondsRemaining.toString())
                } else {
                    // 31-60s: show seconds countdown (not static notice)
                    LangService.getText("battle_timer_critical", "{timer_seconds}" to secondsRemaining.toString())
                }
                players.forEach { player ->
                    if (!TurnTimerService.isSendingActionBar(battleId, player.uuid)) {
                        player.sendMessage(text, true)
                    }
                }
            } else if (secondsRemaining <= 300) {
                // Normal display: show minutes and seconds
                val minutes = secondsRemaining / 60
                val secs = secondsRemaining % 60
                val text = LangService.getText(
                    "battle_timer_normal",
                    "{timer_minutes}" to minutes.toString(),
                    "{timer_seconds}" to secs.toString()
                )
                players.forEach { player ->
                    if (!TurnTimerService.isSendingActionBar(battleId, player.uuid)) {
                        player.sendMessage(text, true)
                    }
                }
            }

            delay(1000L)
        }

        // Time's up - determine winner by remaining HP
        onTimeout(battleId, matchId, playerUuids)
    }

    private fun onTimeout(battleId: UUID, matchId: UUID, playerUuids: List<UUID>) {
        ServiceLocator.server?.execute {
            val battle = BattleRegistry.getBattle(battleId)
            if (battle == null) {
                CobbleRankedMod.logger.warn("[BattleTimer] Battle $battleId no longer exists on timeout")
                return@execute
            }

            val players = getOnlinePlayers(playerUuids)
            players.forEach {
                it.sendMessage(LangService.getText("battle_timeout_message"), false)
            }

            // Determine winner by (1) Pokémon still ALIVE, then (2) total remaining HP%.
            // Ranking alive-count FIRST is what the tie-break is meant to do: a player who is ahead on
            // Pokémon remaining must NOT lose to a raw HP% snapshot (e.g. 3 full mons should beat 6
            // mons at 45%). Uses BattlePokemon.health for both the alive test and the HP numerator so
            // alive-status and the ratio stay consistent. Triple = (uuid, aliveCount, hpPercent).
            val standings = playerUuids.mapNotNull { uuid ->
                val actor = battle.actors.find { it.uuid == uuid } ?: return@mapNotNull null
                val alive = actor.pokemonList.count { it.health > 0 }
                val totalMaxHp = actor.pokemonList.sumOf { it.effectedPokemon.maxHealth }
                val totalCurrentHp = actor.pokemonList.sumOf { it.health }
                Triple(uuid, alive, if (totalMaxHp > 0) totalCurrentHp.toDouble() / totalMaxHp else 0.0)
            }

            if (standings.size < 2) {
                // Can't determine winner - treat as draw/admin cancel
                CobbleRankedMod.logger.warn("[BattleTimer] Cannot determine winner for battle $battleId, cancelling")
                ServiceLocator.battleCoordinator.endMatch(
                    matchId,
                    MatchResult(
                        winnerUuids = emptyList(),
                        loserUuids = emptyList(),
                        reason = EndReason.TIMEOUT
                    )
                )
                return@execute
            }

            val sorted = standings.sortedWith(
                compareByDescending<Triple<UUID, Int, Double>> { it.second }.thenByDescending { it.third }
            )
            val top = sorted[0]
            val second = sorted[1]

            // Genuine draw: identical alive-count AND HP% within epsilon (e.g. a mutual full-HP stall).
            // Without this, Kotlin's stable sort silently handed the "win" to whoever was first in
            // playerUuids order (= match-creation order), applying ELO on a true tie. Empty winner/loser
            // lists route through EndHandler.handleDraw (no ELO change).
            if (top.second == second.second && kotlin.math.abs(top.third - second.third) < 1e-6) {
                CobbleRankedMod.logger.info("[BattleTimer] Battle $battleId timed out TIED (alive=${top.second}, hp%=${top.third}) — declaring draw (no ELO)")
                ServiceLocator.battleCoordinator.endMatch(
                    matchId,
                    MatchResult(
                        winnerUuids = emptyList(),
                        loserUuids = emptyList(),
                        reason = EndReason.TIMEOUT
                    )
                )
                return@execute
            }

            val winnerUuid = top.first
            val loserUuid = second.first

            CobbleRankedMod.logger.info("[BattleTimer] Battle $battleId timed out. Winner=$winnerUuid (alive=${top.second} hp%=${top.third}) over loser=$loserUuid (alive=${second.second} hp%=${second.third})")

            // Capture actual HP and fainted counts from battle actors
            val hpRemaining = mutableMapOf<UUID, Int>()
            val faintedCounts = mutableMapOf<UUID, Int>()
            for (actor in battle.actors) {
                val uuid = actor.uuid
                hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
                faintedCounts[uuid] = actor.pokemonList.count { it.health <= 0 }
            }

            ServiceLocator.battleCoordinator.endMatch(
                matchId,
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

    private fun getOnlinePlayers(uuids: List<UUID>): List<ServerPlayerEntity> {
        val server = ServiceLocator.server ?: return emptyList()
        return uuids.mapNotNull { server.playerManager.getPlayer(it) }
    }
}
