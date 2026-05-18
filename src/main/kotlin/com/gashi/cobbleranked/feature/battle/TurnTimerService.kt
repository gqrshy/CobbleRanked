package com.gashi.cobbleranked.feature.battle

import com.cobblemon.mod.common.api.battles.model.actor.BattleActor
import com.cobblemon.mod.common.battles.*
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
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
 * Turn timer for ranked battles.
 * Auto-selects a move if player doesn't act within the time limit.
 */
object TurnTimerService {
    private val logger = LoggerFactory.getLogger("CobbleRanked-TurnTimer")
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val activeTimers = ConcurrentHashMap<UUID, MutableMap<UUID, Job>>()
    private val turnStartTimes = ConcurrentHashMap<UUID, MutableMap<UUID, Long>>()
    // Track which players currently have turn timer showing action bar (for other services to check)
    private val sendingActionBar = ConcurrentHashMap<UUID, MutableSet<UUID>>()

    // Track auto-select attempts per actor to rotate through available options (prevents infinite loop)
    private val autoSelectAttempts = ConcurrentHashMap<UUID, Int>()

    private val soundConfig get() = ServiceLocator.config.sounds

    /**
     * Start a turn timer for a battle actor.
     */
    fun startTimer(battleId: UUID, actor: BattleActor, timeoutSeconds: Int) {
        cancelTimer(battleId, actor.uuid)

        turnStartTimes.computeIfAbsent(battleId) { ConcurrentHashMap() }[actor.uuid] = System.currentTimeMillis()
        sendingActionBar.computeIfAbsent(battleId) { ConcurrentHashMap.newKeySet() }.add(actor.uuid)

        // Notify player timer service that a turn started for this player
        if (PlayerTimerService.isActive(battleId)) {
            PlayerTimerService.onTurnStart(battleId, actor.uuid)
        }

        val job = timerScope.launch {
            // Calculate thresholds
            val threshold50 = (timeoutSeconds * 0.5).toInt()
            val threshold30 = (timeoutSeconds * 0.3).toInt()
            val threshold20 = (timeoutSeconds * 0.2).toInt()

            var hasPlayed30Warning = false

            for (secondsRemaining in timeoutSeconds downTo 1) {
                if (actor is PlayerBattleActor) {
                    actor.entity?.let { player ->
                        // 4 stages with different colors and sounds
                        val actionBarText = when {
                            secondsRemaining <= threshold20 -> {
                                // Critical zone (red): Play sound every second
                                SoundUtil.playSound(player, soundConfig.battle.turnTimer20Percent)
                                LangService.getText("turn_timer_critical", "{timer_seconds}" to secondsRemaining.toString())
                            }
                            secondsRemaining <= threshold30 -> {
                                // Urgent zone (orange): Play warning sound once
                                if (!hasPlayed30Warning) {
                                    hasPlayed30Warning = true
                                    SoundUtil.playSound(player, soundConfig.battle.turnTimer30Percent)
                                }
                                LangService.getText("turn_timer_urgent", "{timer_seconds}" to secondsRemaining.toString())
                            }
                            secondsRemaining <= threshold50 -> {
                                // Warning zone (yellow)
                                LangService.getText("turn_timer_warning", "{timer_seconds}" to secondsRemaining.toString())
                            }
                            else -> {
                                // Normal zone (white)
                                LangService.getText("turn_timer_normal", "{timer_seconds}" to secondsRemaining.toString())
                            }
                        }
                        player.sendMessage(buildCombinedActionBar(battleId, actor, actionBarText), true)
                    }
                }
                delay(1000L)
            }

            onTimeout(battleId, actor)
        }

        activeTimers.computeIfAbsent(battleId) { ConcurrentHashMap() }[actor.uuid] = job
    }

    /**
     * Cancel a turn timer when player manually acts.
     */
    fun cancelTimer(battleId: UUID, actorUuid: UUID) {
        activeTimers[battleId]?.remove(actorUuid)?.cancel()
        turnStartTimes[battleId]?.remove(actorUuid)
        sendingActionBar[battleId]?.remove(actorUuid)
        // Reset auto-select attempt counter when player makes a successful choice
        autoSelectAttempts.remove(actorUuid)

        // Notify player timer service that the turn ended (adds increment)
        if (PlayerTimerService.isActive(battleId)) {
            PlayerTimerService.onTurnEnd(battleId, actorUuid)
        }

        ServiceLocator.server?.playerManager?.playerList?.find { it.uuid == actorUuid }
            ?.sendMessage(Text.literal(""), true)
    }

    /**
     * Get remaining time in seconds.
     */
    fun getRemainingTime(battleId: UUID, actorUuid: UUID, maxSeconds: Int): Int {
        val startTime = turnStartTimes[battleId]?.get(actorUuid) ?: return 0
        val elapsed = (System.currentTimeMillis() - startTime) / 1000
        return maxOf(0, maxSeconds - elapsed.toInt())
    }

    /**
     * Check if turn timer is currently showing action bar for this battle+actor.
     * Used by BattleTimerService/PlayerTimerService to avoid conflicting displays.
     */
    fun isSendingActionBar(battleId: UUID, actorUuid: UUID): Boolean {
        return sendingActionBar[battleId]?.contains(actorUuid) == true
    }

    /**
     * Clean up all timers for a battle.
     */
    fun cleanupBattle(battleId: UUID) {
        activeTimers.remove(battleId)?.values?.forEach { it.cancel() }
        // Clear auto-select attempt counters for actors in this battle
        turnStartTimes.remove(battleId)?.keys?.forEach { actorUuid ->
            autoSelectAttempts.remove(actorUuid)
        }
        sendingActionBar.remove(battleId)?.clear()
        // Clean up player timers
        PlayerTimerService.stopTimer(battleId)
    }

    fun shutdown() {
        timerScope.cancel()
        activeTimers.clear()
        turnStartTimes.clear()
        autoSelectAttempts.clear()
        sendingActionBar.clear()
    }

    private fun onTimeout(battleId: UUID, actor: BattleActor) {
        ServiceLocator.server?.execute {
            if (actor is PlayerBattleActor) {
                actor.entity?.sendMessage(LangService.getText("turn_timeout_message"), false)
            }
            autoSelectMove(actor)
            // Stop player timer countdown and add increment (same as cancelTimer path)
            if (PlayerTimerService.isActive(battleId)) {
                PlayerTimerService.onTurnEnd(battleId, actor.uuid)
            }
            activeTimers[battleId]?.remove(actor.uuid)
            turnStartTimes[battleId]?.remove(actor.uuid)
            sendingActionBar[battleId]?.remove(actor.uuid)
        }
    }

    private fun autoSelectMove(actor: BattleActor) {
        val request = actor.request ?: return
        // Force switch must always be responded to, even when wait is set (double KO scenario)
        if (request.wait && !request.forceSwitch.any { it }) return

        val responses = mutableListOf<ShowdownActionResponse>()

        // Track which Pokemon have been selected for switching this turn
        // (prevents "can only switch in once" error in doubles when multiple Pokemon need to switch)
        val selectedSwitchUuids = mutableSetOf<UUID>()

        // Increment attempt counter for this actor (for rotation through available Pokemon)
        val attemptCount = autoSelectAttempts.compute(actor.uuid) { _, v -> (v ?: 0) + 1 } ?: 1

        for (i in actor.activePokemon.indices) {
            val battlePokemon = actor.activePokemon[i]
            val mustSwitch = request.forceSwitch.getOrNull(i) ?: false

            if (mustSwitch) {
                val available = actor.pokemonList.filter { pokemon ->
                    pokemon.health > 0 &&
                    !actor.getSide().activePokemon.any { it.battlePokemon?.uuid == pokemon.uuid } &&
                    pokemon.uuid !in selectedSwitchUuids  // Exclude already selected Pokemon this turn
                }
                if (available.isNotEmpty()) {
                    // After trying all available Pokemon once, fall back to Pass to break infinite loop
                    // This handles cases where all Pokemon have switch-in restrictions
                    if (attemptCount > available.size) {
                        logger.warn("All ${available.size} available Pokemon rejected for actor ${actor.uuid} after $attemptCount attempts, sending Pass")
                        responses.add(PassActionResponse)
                    } else {
                        // Rotate through available Pokemon based on attempt count
                        val selectedIndex = (attemptCount - 1) % available.size
                        val selectedPokemon = available[selectedIndex]
                        selectedSwitchUuids.add(selectedPokemon.uuid)
                        responses.add(SwitchActionResponse(selectedPokemon.uuid))
                    }
                } else {
                    responses.add(PassActionResponse)
                }
                continue
            }

            val activeList = request.active
            val moveset = if (activeList != null && activeList.size > i) activeList[i] else null
            val currentHealth = battlePokemon.battlePokemon?.effectedPokemon?.currentHealth ?: 0

            if (moveset == null || currentHealth <= 0) {
                responses.add(PassActionResponse)
                continue
            }

            val selectedMove = moveset.moves.firstOrNull { move ->
                move.canBeUsed() && (move.mustBeUsed() || move.getTargets(battlePokemon)?.isNotEmpty() == true)
            }

            if (selectedMove != null) {
                var targetPnx: String? = null
                if (!selectedMove.mustBeUsed()) {
                    val targets = selectedMove.getTargets(battlePokemon)
                    val target = targets?.firstOrNull { it is ActiveBattlePokemon && !it.isAllied(battlePokemon) }
                        ?: targets?.firstOrNull { it is ActiveBattlePokemon }
                    targetPnx = (target as? ActiveBattlePokemon)?.getPNX()
                }
                responses.add(MoveActionResponse(selectedMove.id, targetPnx, null))
            } else {
                responses.add(MoveActionResponse("struggle", null, null))
            }
        }

        try {
            actor.setActionResponses(responses)
        } catch (e: Exception) {
            logger.warn("Failed to auto-select move for actor ${actor.uuid}: ${e.message}")
        }

        // Detect total knockout: if all actors have zero healthy Pokemon, force-end the battle
        // This handles double-KO scenarios where Cobblemon may not fire BATTLE_VICTORY
        if (responses.all { it is PassActionResponse }) {
            checkTotalKnockout(actor)
        }
    }

    /**
     * Build combined action bar text: turn countdown + battle/player timer info.
     * Prevents flickering by sending a single message with all timer info.
     */
    private fun buildCombinedActionBar(battleId: UUID, actor: BattleActor, turnText: Text): Text {
        val result = Text.empty().append(turnText)

        // Append battle timer if active
        val battleRemaining = BattleTimerService.getRemainingSeconds(battleId)
        if (battleRemaining > 0) {
            val color = when {
                battleRemaining <= 30 -> "§c"
                battleRemaining <= 60 -> "§6"
                else -> "§e"
            }
            val minutes = battleRemaining / 60
            val seconds = battleRemaining % 60
            val timeStr = if (minutes > 0) "${minutes}:${seconds.toString().padStart(2, '0')}" else "${seconds}s"
            result.append(Text.literal(" §8| ${color}⏱ $timeStr"))
        }

        // Append player timer if active (Showdown/Chess style)
        if (PlayerTimerService.isActive(battleId) && actor is PlayerBattleActor) {
            val mySeconds = PlayerTimerService.getRemainingSeconds(battleId, actor.uuid)
            val otherUuid = PlayerTimerService.getOtherPlayerUuid(battleId, actor.uuid)
            if (otherUuid != null) {
                val otherSeconds = PlayerTimerService.getRemainingSeconds(battleId, otherUuid)
                val myFormatted = formatPlayerTime(mySeconds)
                val otherFormatted = formatPlayerTime(otherSeconds)
                result.append(Text.literal(" §8| §a$myFormatted §7vs §c$otherFormatted"))
            }
        }

        return result
    }

    private fun formatPlayerTime(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        return "${m}:${s.toString().padStart(2, '0')}"
    }

    /**
     * Check if all actors in the battle have zero healthy Pokemon (double KO / total knockout).
     * If so, force-end the match as a draw since Cobblemon may not fire BATTLE_VICTORY.
     */
    private fun checkTotalKnockout(actor: BattleActor) {
        val battle = actor.battle ?: return
        val allWiped = battle.actors.all { battler ->
            battler.pokemonList.all { it.health <= 0 }
        }
        if (!allWiped) return

        val battleId = battle.battleId
        val matchId = ServiceLocator.battleStateManager.getAllMatches()
            .firstOrNull { match ->
                val state = match.state
                state is com.gashi.cobbleranked.core.model.match.MatchState.InProgress && state.battleId == battleId
            }?.id ?: return

        logger.warn("[TurnTimerService] Total knockout detected for battle $battleId - force-ending match $matchId as draw")
        CobbleRankedMod.logger.warn("[TurnTimerService] Total knockout detected - all Pokemon fainted on both sides. Force-ending match $matchId")

        ServiceLocator.battleCoordinator.endMatch(
            matchId,
            MatchResult(
                winnerUuids = emptyList(),
                loserUuids = emptyList(),
                reason = EndReason.TIMEOUT
            )
        )
    }
}
