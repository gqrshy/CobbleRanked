package com.gashi.cobbleranked.feature.battle

import com.cobblemon.mod.common.battles.BattleRegistry
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.*
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-player cumulative clock (Showdown/chess style): each player has a thinking budget that only
 * runs while THEY owe a choice. A real move adds the increment back (capped at the budget); a turn
 * the server had to auto-pick adds nothing. Whoever reaches zero LOSES the match.
 *
 * 2.0.95: time is charged in real elapsed milliseconds ([PlayerClock]) instead of one whole second
 * per loop pass, warnings at 60 s and 15 s left, and explicit Spanish result messages.
 */
object PlayerTimerService {
    private val logger = LoggerFactory.getLogger("CobbleRanked-PlayerTimer")
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val clocks = ConcurrentHashMap<UUID, MutableMap<UUID, PlayerClock>>()
    private val battleConfig = ConcurrentHashMap<UUID, PlayerTimerConfig>()
    private val activeCountdowns = ConcurrentHashMap<UUID, MutableMap<UUID, Job>>()

    data class PlayerTimerConfig(
        val matchId: UUID,
        val incrementSeconds: Int,
        val playerUuids: List<UUID>,
        val tieBreakSystem: com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem,
        val totalSeconds: Int = 0
    )

    // Monotonic: a wall-clock adjustment must never make anyone lose on time.
    private fun now() = System.nanoTime() / 1_000_000L

    // Warnings already given, per "battleId:player" (kept across turns: a warning repeats only after
    // the clock climbed back above its threshold).
    private val warnings = ConcurrentHashMap<String, MutableSet<Int>>()

    private fun clock(battleId: UUID, playerUuid: UUID): PlayerClock? = clocks[battleId]?.get(playerUuid)

    fun startTimer(
        battleId: UUID,
        matchId: UUID,
        playerUuids: List<UUID>,
        totalSeconds: Int,
        incrementSeconds: Int,
        tieBreakSystem: com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem
    ) {
        stopTimer(battleId)
        battleConfig[battleId] = PlayerTimerConfig(matchId, incrementSeconds, playerUuids, tieBreakSystem, totalSeconds)
        val map = ConcurrentHashMap<UUID, PlayerClock>()
        playerUuids.forEach { map[it] = PlayerClock(totalSeconds * 1000L, incrementSeconds * 1000L) }
        clocks[battleId] = map
        logger.info("[PlayerTimer] Started player timers for battle $battleId: ${totalSeconds}s per player, +${incrementSeconds}s increment")
    }

    /** The player now owes a choice: their clock runs. Re-arming keeps the original start. */
    fun onTurnStart(battleId: UUID, playerUuid: UUID) {
        val config = battleConfig[battleId] ?: return
        val c = clock(battleId, playerUuid) ?: return
        synchronized(c) { c.start(now()) }
        val jobs = activeCountdowns.computeIfAbsent(battleId) { ConcurrentHashMap() }
        if (jobs[playerUuid]?.isActive == true) return
        jobs[playerUuid] = timerScope.launch { runPlayerCountdown(battleId, config, playerUuid) }
    }

    /**
     * The player's window closed. [creditIncrement] is true for a real choice, false when the server
     * auto-picked for an expired turn (no refill for not playing).
     */
    @JvmOverloads
    fun onTurnEnd(battleId: UUID, playerUuid: UUID, creditIncrement: Boolean = true) {
        activeCountdowns[battleId]?.remove(playerUuid)?.cancel()
        val c = clock(battleId, playerUuid) ?: return
        val exhausted = synchronized(c) { c.stop(now(), creditIncrement); c.exhausted }
        // The clock hit zero inside this window but the countdown had not fired yet (or was just
        // cancelled): the player still loses on time, whatever choice was made in the meantime.
        if (exhausted) {
            val config = battleConfig[battleId] ?: return
            val other = config.playerUuids.firstOrNull { it != playerUuid } ?: return
            onPlayerTimeout(battleId, config, playerUuid, other)
        }
    }

    /**
     * If this player's clock is already at zero, stop it, schedule the time loss and return true.
     * Called BEFORE a choice (the player's or the server's auto-pick) reaches Showdown: Cobblemon
     * writes the choice to the simulator inside setActionResponses, so a winning move sent after
     * zero would otherwise produce a |win| that the loss could no longer override.
     */
    @JvmStatic
    fun claimTimeoutIfOut(battleId: UUID, playerUuid: UUID): Boolean {
        val c = clock(battleId, playerUuid) ?: return false
        val out = synchronized(c) {
            if (!c.isOut(now())) return false
            c.stop(now(), creditIncrement = false)
            true
        }
        if (!out) return false
        activeCountdowns[battleId]?.remove(playerUuid)?.cancel()
        val config = battleConfig[battleId] ?: return true
        val other = config.playerUuids.firstOrNull { it != playerUuid } ?: return true
        onPlayerTimeout(battleId, config, playerUuid, other)
        return true
    }

    fun stopTimer(battleId: UUID) {
        activeCountdowns.remove(battleId)?.values?.forEach { it.cancel() }
        clocks.remove(battleId)
        warnings.keys.removeIf { it.startsWith("$battleId:") }
        battleConfig.remove(battleId)
    }

    fun shutdown() {
        timerScope.cancel()
        activeCountdowns.clear()
        clocks.clear()
        warnings.clear()
        battleConfig.clear()
    }

    fun getRemainingSeconds(battleId: UUID, playerUuid: UUID): Int {
        val c = clock(battleId, playerUuid) ?: return 0
        val ms = synchronized(c) { c.remainingMs(now()) }
        return (ms / 1000).toInt().coerceAtLeast(0)
    }

    /** Thinking time consumed so far by this player, or null if no clock runs for this battle. */
    fun getUsedMillis(battleId: UUID, playerUuid: UUID): Long? {
        val c = clock(battleId, playerUuid) ?: return null
        return synchronized(c) { c.usedMs(now()) }
    }

    fun getOtherPlayerUuid(battleId: UUID, playerUuid: UUID): UUID? =
        battleConfig[battleId]?.playerUuids?.firstOrNull { it != playerUuid }

    fun isActive(battleId: UUID): Boolean = battleConfig.containsKey(battleId)

    private suspend fun runPlayerCountdown(battleId: UUID, config: PlayerTimerConfig, playerUuid: UUID) {
        val otherUuid = config.playerUuids.firstOrNull { it != playerUuid } ?: return
        val warned = warnings.computeIfAbsent("$battleId:$playerUuid") { ConcurrentHashMap.newKeySet() }
        while (true) {
            val c = clock(battleId, playerUuid) ?: return
            val remainingMs = synchronized(c) { if (!c.isRunning) null else c.remainingMs(now()) } ?: return
            if (remainingMs <= 0) {
                onPlayerTimeout(battleId, config, playerUuid, otherUuid)
                return
            }
            val secondsLeft = ((remainingMs + 999) / 1000).toInt()
            val player = getOnlinePlayer(playerUuid)
            if (player != null) {
                if (!TurnTimerService.isSendingActionBar(battleId, playerUuid)) {
                    player.sendMessage(formatTimerDisplay(secondsLeft, getRemainingSeconds(battleId, otherUuid)), true)
                }
                // Re-arm a warning once the clock climbs back above it (increment refund).
                warned.removeAll { secondsLeft > it }
                for (threshold in listOf(60, 15)) {
                    if (secondsLeft <= threshold && warned.add(threshold)) {
                        player.sendMessage(
                            Text.literal("§c⏱ Te quedan §l$secondsLeft s§c de tiempo total en este combate. Si llega a 0, pierdes."),
                            false
                        )
                        val sounds = ServiceLocator.config.sounds.battle
                        SoundUtil.playSound(player, if (threshold <= 15) sounds.battleTime10s else sounds.battleTime60s)
                    }
                }
            }
            delay(minOf(1000L, remainingMs.coerceAtLeast(50)))
        }
    }

    private fun formatTimerDisplay(myTime: Int, opponentTime: Int): Text =
        Text.literal("§f⏱ §a${formatTime(myTime)} §7| §c${formatTime(opponentTime)}")

    private fun formatTime(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        val color = when {
            seconds <= 15 -> "§c"
            seconds <= 60 -> "§6"
            else -> "§a"
        }
        return "$color$m:${s.toString().padStart(2, '0')}"
    }

    private fun onPlayerTimeout(battleId: UUID, config: PlayerTimerConfig, timedOutPlayer: UUID, otherPlayer: UUID) {
        ServiceLocator.server?.execute {
            // Stale-closure guard: the player's move may have been processed in the meantime.
            val c = clock(battleId, timedOutPlayer) ?: return@execute
            val stillOut = synchronized(c) { c.isOut(now()) }
            if (!stillOut) {
                logger.debug("[PlayerTimer] Timeout for $timedOutPlayer in battle $battleId no longer applies")
                return@execute
            }
            if (ServiceLocator.battleCoordinator.isEnding(config.matchId)) return@execute
            val battle = BattleRegistry.getBattle(battleId)
            if (battle == null) {
                logger.warn("[PlayerTimer] Battle $battleId no longer exists on timeout")
                return@execute
            }
            if (BattleTerminator.hasPendingResult(battle)) {
                logger.info("[PlayerTimer] Clock ran out in battle $battleId after Showdown decided it; keeping the real result")
                return@execute
            }
            synchronized(c) { c.stop(now(), creditIncrement = false) }

            val timedOutName = getPlayerName(timedOutPlayer)
            logger.info("[PlayerTimer] Player $timedOutName ran out of time in battle $battleId")
            // Showdown rule: running out of your own clock LOSES, always (no tie-break).
            getOnlinePlayer(timedOutPlayer)?.sendMessage(
                Text.literal("§c§l⏱ Has perdido por tiempo: §cse te acabó el tiempo total del combate."), false
            )
            getOnlinePlayer(otherPlayer)?.sendMessage(
                Text.literal("§a§l⏱ $timedOutName se quedó sin tiempo. §a¡Ganas el combate!"), false
            )

            val hpRemaining = mutableMapOf<UUID, Int>()
            val faintedCounts = mutableMapOf<UUID, Int>()
            for (actor in battle.actors) {
                val uuid = actor.uuid
                hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
                faintedCounts[uuid] = battle.actors.filter { it !== actor }
                    .sumOf { other -> other.pokemonList.count { it.health <= 0 } }
            }
            BattleTerminator.forceLoss(battleId, timedOutPlayer)
            ServiceLocator.battleCoordinator.endMatch(
                config.matchId,
                MatchResult(
                    winnerUuids = listOf(otherPlayer),
                    loserUuids = listOf(timedOutPlayer),
                    reason = EndReason.TIMEOUT,
                    faintedCounts = faintedCounts,
                    hpRemaining = hpRemaining
                )
            )
        }
    }

    private fun getOnlinePlayer(uuid: UUID): ServerPlayerEntity? = ServiceLocator.server?.playerManager?.getPlayer(uuid)

    private fun getPlayerName(uuid: UUID): String = getOnlinePlayer(uuid)?.name?.string ?: "Player_${uuid.toString().take(8)}"
}
