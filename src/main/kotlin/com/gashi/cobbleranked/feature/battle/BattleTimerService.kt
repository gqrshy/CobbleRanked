package com.gashi.cobbleranked.feature.battle

import com.cobblemon.mod.common.battles.BattleRegistry
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.infrastructure.config.model.MatchTimerDisplay
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.*
import net.minecraft.entity.boss.BossBar
import net.minecraft.entity.boss.CommandBossBar
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.Identifier
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object BattleTimerService {
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val activeTimers = ConcurrentHashMap<UUID, Job>()
    private val remainingSeconds = ConcurrentHashMap<UUID, Int>()
    private val displayModes = ConcurrentHashMap<UUID, MatchTimerDisplay>()
    private val bossBars = ConcurrentHashMap<UUID, CommandBossBar>()

    private val soundConfig get() = ServiceLocator.config.sounds.battle
    private val warningSeconds get() = ServiceLocator.config.battle.timers.battleTimeWarningSeconds

    fun startTimer(
        battleId: UUID,
        matchId: UUID,
        playerUuids: List<UUID>,
        totalSeconds: Int,
        displayMode: MatchTimerDisplay = MatchTimerDisplay.ACTION_BAR
    ) {
        stopTimer(battleId)

        remainingSeconds[battleId] = totalSeconds
        displayModes[battleId] = displayMode
        if (displayMode == MatchTimerDisplay.BOSS_BAR) {
            createBossBar(battleId, playerUuids, totalSeconds, totalSeconds)
        }

        val job = timerScope.launch {
            runBattleCountdown(battleId, matchId, playerUuids, totalSeconds)
        }
        activeTimers[battleId] = job
    }

    fun stopTimer(battleId: UUID) {
        activeTimers.remove(battleId)?.cancel()
        remainingSeconds.remove(battleId)
        displayModes.remove(battleId)
        removeBossBar(battleId)
    }

    fun cleanupBattle(battleId: UUID) = stopTimer(battleId)

    fun shutdown() {
        timerScope.cancel()
        activeTimers.clear()
        remainingSeconds.clear()
        displayModes.clear()
        bossBars.clear()
    }

    fun getRemainingSeconds(battleId: UUID): Int = remainingSeconds[battleId] ?: 0

    fun isBossBarMode(battleId: UUID): Boolean = displayModes[battleId] == MatchTimerDisplay.BOSS_BAR

    private fun createBossBar(battleId: UUID, playerUuids: List<UUID>, remaining: Int, total: Int) {
        ServiceLocator.server?.execute {
            val server = ServiceLocator.server ?: return@execute
            val manager = server.bossBarManager
            val id = Identifier.of("cobbleranked", "match_${battleId}")
            manager.get(id)?.let { manager.remove(it) }
            val bossBar = manager.add(id, bossBarTitle(remaining))
            bossBar.percent = (remaining.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f)
            bossBar.color = bossBarColor(remaining)
            bossBar.style = BossBar.Style.PROGRESS
            bossBar.setDarkenSky(false)
            bossBar.setDragonMusic(false)
            bossBar.setThickenFog(false)
            playerUuids.forEach { uuid -> bossBar.addPlayer(uuid) }
            bossBars[battleId] = bossBar
        }
    }

    private fun updateBossBar(battleId: UUID, remaining: Int, total: Int) {
        ServiceLocator.server?.execute {
            val bossBar = bossBars[battleId] ?: return@execute
            bossBar.name = bossBarTitle(remaining)
            bossBar.percent = (remaining.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f)
            bossBar.color = bossBarColor(remaining)
        }
    }

    private fun removeBossBar(battleId: UUID) {
        ServiceLocator.server?.execute {
            val server = ServiceLocator.server
            bossBars.remove(battleId)?.let { bar ->
                server?.bossBarManager?.remove(bar)
            }
        }
    }

    private fun bossBarTitle(remaining: Int): Text {
        val minutes = remaining / 60
        val seconds = remaining % 60
        val timeStr = if (minutes > 0) "${minutes}:${seconds.toString().padStart(2, '0')}" else "${seconds}s"
        return LangService.getText("battle_timer_bossbar_title", "{timer_time}" to timeStr)
    }

    private fun bossBarColor(remaining: Int): BossBar.Color = when {
        remaining <= 30 -> BossBar.Color.RED
        remaining <= 60 -> BossBar.Color.YELLOW
        else -> BossBar.Color.GREEN
    }

    private suspend fun runBattleCountdown(
        battleId: UUID,
        matchId: UUID,
        playerUuids: List<UUID>,
        totalSeconds: Int
    ) {
        val warningThresholds = warningSeconds.sortedDescending().toMutableList()
        val playedWarnings = mutableSetOf<Int>()
        val isBossBar = displayModes[battleId] == MatchTimerDisplay.BOSS_BAR

        for (secondsRemaining in totalSeconds downTo 1) {
            remainingSeconds[battleId] = secondsRemaining

            val players = getOnlinePlayers(playerUuids)
            if (players.isEmpty()) return

            if (BattleRegistry.getBattle(battleId) == null) return

            // Warning sounds at configured thresholds.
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

            if (isBossBar) {
                updateBossBar(battleId, secondsRemaining, totalSeconds)
            } else if (secondsRemaining <= 60) {
                val text = if (secondsRemaining <= 30) {
                    if (secondsRemaining <= 10) {
                        players.forEach { SoundUtil.playSound(it, soundConfig.battleTime10s) }
                    }
                    LangService.getText("battle_timer_critical", "{timer_seconds}" to secondsRemaining.toString())
                } else {
                    LangService.getText("battle_timer_critical", "{timer_seconds}" to secondsRemaining.toString())
                }
                players.forEach { player ->
                    if (!TurnTimerService.isSendingActionBar(battleId, player.uuid)) {
                        player.sendMessage(text, true)
                    }
                }
            } else if (secondsRemaining <= 300) {
                val normalInterval = ServiceLocator.config.battle.gui.battleTimerNormalIntervalSeconds.coerceAtLeast(1)
                if (secondsRemaining % normalInterval == 0) {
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
            }

            delay(1000L)
        }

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

            val hpPercentages = playerUuids.mapNotNull { uuid ->
                val actor = battle.actors.find { it.uuid == uuid }
                if (actor == null) return@mapNotNull null
                val totalMaxHp = actor.pokemonList.sumOf { it.effectedPokemon.maxHealth }
                val totalCurrentHp = actor.pokemonList.sumOf { it.effectedPokemon.currentHealth }
                uuid to if (totalMaxHp > 0) totalCurrentHp.toDouble() / totalMaxHp else 0.0
            }

            if (hpPercentages.size < 2) {
                CobbleRankedMod.logger.warn("[BattleTimer] Cannot determine winner by HP for battle $battleId, cancelling")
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

            val sorted = hpPercentages.sortedByDescending { it.second }

            if (sorted[0].second == sorted[1].second) {
                CobbleRankedMod.logger.info("[BattleTimer] Battle $battleId timed out with equal HP — draw")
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

            val winnerUuid = sorted[0].first
            val loserUuid = sorted[1].first

            CobbleRankedMod.logger.info("[BattleTimer] Battle $battleId timed out. Winner by HP: $winnerUuid")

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
