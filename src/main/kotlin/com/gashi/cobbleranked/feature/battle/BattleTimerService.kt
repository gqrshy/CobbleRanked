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
import net.minecraft.text.Text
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
            // Never stop silently (2.0.95): a match left with nobody online, or whose battle is gone,
            // used to stay registered until something else noticed. Close it here instead.
            if (players.isEmpty() || BattleRegistry.getBattle(battleId) == null) {
                closeAbandoned(battleId, matchId, noPlayers = players.isEmpty())
                return
            }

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

    /**
     * The match timer expired. Decided by [MatchTimerTiebreak]: first the stall rule (whoever used
     * clearly more of their own clock loses), then Pokemon remaining, then % HP, then a draw.
     */
    private fun onTimeout(battleId: UUID, matchId: UUID, playerUuids: List<UUID>) {
        ServiceLocator.server?.execute {
            if (ServiceLocator.battleCoordinator.isEnding(matchId)) return@execute
            val battle = BattleRegistry.getBattle(battleId)
            if (battle == null) {
                CobbleRankedMod.logger.warn("[BattleTimer] Battle $battleId no longer exists on timeout")
                closeAbandoned(battleId, matchId, noPlayers = false)
                return@execute
            }
            if (BattleTerminator.hasPendingResult(battle)) {
                CobbleRankedMod.logger.info("[BattleTimer] Match timer expired in battle $battleId but Showdown already decided it; keeping the real result")
                return@execute
            }

            val players = getOnlinePlayers(playerUuids)
            players.forEach {
                it.sendMessage(LangService.getText("battle_timeout_message"), false)
            }

            val standings = playerUuids.mapNotNull { uuid ->
                val actor = battle.actors.find { it.uuid == uuid } ?: return@mapNotNull null
                val alive = actor.pokemonList.count { it.health > 0 }
                val totalMaxHp = actor.pokemonList.sumOf { it.effectedPokemon.maxHealth }
                val totalCurrentHp = actor.pokemonList.sumOf { it.health }
                MatchTimerTiebreak.Standing(
                    uuid = uuid,
                    alive = alive,
                    hpFraction = if (totalMaxHp > 0) totalCurrentHp.toDouble() / totalMaxHp else 0.0,
                    usedMs = PlayerTimerService.getUsedMillis(battleId, uuid)
                )
            }

            val hpRemaining = mutableMapOf<UUID, Int>()
            val faintedCounts = mutableMapOf<UUID, Int>()
            for (actor in battle.actors) {
                hpRemaining[actor.uuid] = actor.pokemonList.sumOf { it.health }
                faintedCounts[actor.uuid] = battle.actors.filter { it !== actor }
                    .sumOf { other -> other.pokemonList.count { it.health <= 0 } }
            }

            if (standings.size < 2) {
                CobbleRankedMod.logger.warn("[BattleTimer] Cannot determine winner for battle $battleId, closing as a draw")
                ServiceLocator.battleCoordinator.endMatch(matchId, MatchResult(emptyList(), emptyList(), EndReason.TIMEOUT))
                return@execute
            }

            val format = ServiceLocator.battleStateManager.getMatch(matchId)?.format
            val fmt = format?.let { ServiceLocator.seasonManager?.currentPreset?.getFormat(it) }
            val marginMs = (fmt?.matchTimerStallMarginSeconds ?: 60) * 1000L
            val ratio = fmt?.matchTimerStallRatio ?: 1.5
            val (a, b) = standings
            when (val outcome = MatchTimerTiebreak.decide(a, b, marginMs, ratio)) {
                is MatchTimerTiebreak.Outcome.Draw -> {
                    CobbleRankedMod.logger.info("[BattleTimer] Battle $battleId timed out TIED ($a vs $b) — declaring draw (no ELO)")
                    ServiceLocator.battleCoordinator.closeMatch(
                        matchId,
                        MatchResult(emptyList(), emptyList(), EndReason.TIMEOUT, faintedCounts = faintedCounts, hpRemaining = hpRemaining),
                        draw = true
                    )
                }
                is MatchTimerTiebreak.Outcome.Win -> {
                    CobbleRankedMod.logger.info(
                        "[BattleTimer] Battle $battleId timed out. Winner=${outcome.winner} loser=${outcome.loser} " +
                            "byStall=${outcome.byStall} ($a vs $b, margin=${marginMs / 1000}s ratio=$ratio)"
                    )
                    if (outcome.byStall) {
                        getPlayer(outcome.loser)?.sendMessage(
                            Text.literal("§c§l⏱ Se acabó el tiempo del combate y has gastado mucho más tiempo que tu rival: §cpierdes por alargar la partida."),
                            false
                        )
                        getPlayer(outcome.winner)?.sendMessage(
                            Text.literal("§a§l⏱ Se acabó el tiempo del combate: §atu rival alargó la partida, ganas tú."),
                            false
                        )
                    }
                    ServiceLocator.battleCoordinator.endMatch(
                        matchId,
                        MatchResult(
                            winnerUuids = listOf(outcome.winner),
                            loserUuids = listOf(outcome.loser),
                            reason = EndReason.TIMEOUT,
                            faintedCounts = faintedCounts,
                            hpRemaining = hpRemaining
                        )
                    )
                }
            }
        }
    }

    /**
     * Close a match the timer can no longer watch: nobody online, or the Cobblemon battle is gone.
     * No result can be attributed, so it is a no-ELO close (a player who left alone already lost
     * through the disconnect handler; this only catches what slipped past it).
     */
    private fun closeAbandoned(battleId: UUID, matchId: UUID, noPlayers: Boolean) {
        val server = ServiceLocator.server
        val work = {
            val coordinator = ServiceLocator.battleCoordinator
            if (coordinator.getMatch(matchId) != null && !coordinator.isEnding(matchId)) {
                CobbleRankedMod.logger.warn(
                    "[BattleTimer] Match $matchId: " + (if (noPlayers) "no player online" else "battle $battleId is gone") +
                        " — closing it (no ELO) instead of leaving it open"
                )
                // 2.4.12 · A vanished battle is stored as BATTLE_GONE by telemetry (the game keeps ADMIN_CANCEL).
                coordinator.closeMatch(
                    matchId,
                    MatchResult(emptyList(), emptyList(), if (noPlayers) EndReason.DISCONNECT else EndReason.ADMIN_CANCEL),
                    telemetryReason = if (noPlayers) null else com.gashi.cobbleranked.feature.telemetry.TelemetryEndReason.BATTLE_GONE
                )
                Unit
            } else {
                stopTimer(battleId)
            }
        }
        if (server == null) work() else server.execute(work)
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? = ServiceLocator.server?.playerManager?.getPlayer(uuid)

    private fun getOnlinePlayers(uuids: List<UUID>): List<ServerPlayerEntity> {
        val server = ServiceLocator.server ?: return emptyList()
        return uuids.mapNotNull { server.playerManager.getPlayer(it) }
    }
}
