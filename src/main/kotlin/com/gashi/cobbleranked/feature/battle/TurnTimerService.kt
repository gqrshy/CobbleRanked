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

object TurnTimerService {
    private val logger = LoggerFactory.getLogger("CobbleRanked-TurnTimer")
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val activeTimers = ConcurrentHashMap<UUID, MutableMap<UUID, Job>>()
    private val turnStartTimes = ConcurrentHashMap<UUID, MutableMap<UUID, Long>>()
    private val sendingActionBar = ConcurrentHashMap<UUID, MutableSet<UUID>>()

    private val autoSelectAttempts = ConcurrentHashMap<UUID, Int>()

    private val battleParticipants = ConcurrentHashMap<UUID, MutableSet<UUID>>()

    // True while autoSelectMove runs; cancelTimer skips increment/counter reset while this is set (avoids double counting).
    @Volatile
    private var autoSelecting = false

    private val soundConfig get() = ServiceLocator.config.sounds

    fun startTimer(battleId: UUID, actor: BattleActor, timeoutSeconds: Int) {
        activeTimers[battleId]?.remove(actor.uuid)?.cancel()
        turnStartTimes[battleId]?.remove(actor.uuid)
        sendingActionBar[battleId]?.remove(actor.uuid)

        val request = actor.request ?: run {
            logger.debug("[TurnTimer] Skipping timer - no request (waiting phase)")
            return
        }
        val active = request.active
        val needsForceSwitch = request.forceSwitch.any { it }
        val needsMoveSelection = !active.isNullOrEmpty() && active.any { it.moves.isNotEmpty() }
        if (!needsForceSwitch && !needsMoveSelection) {
            logger.debug("[TurnTimer] Skipping timer - no move or switch needed")
            return
        }

        turnStartTimes.computeIfAbsent(battleId) { ConcurrentHashMap() }[actor.uuid] = System.currentTimeMillis()
        sendingActionBar.computeIfAbsent(battleId) { ConcurrentHashMap.newKeySet() }.add(actor.uuid)
        battleParticipants.computeIfAbsent(battleId) { ConcurrentHashMap.newKeySet() }.add(actor.uuid)

        if (PlayerTimerService.isActive(battleId)) {
            PlayerTimerService.onTurnStart(battleId, actor.uuid)
        }

        val job = timerScope.launch {
            val threshold50 = (timeoutSeconds * 0.5).toInt()
            val threshold30 = (timeoutSeconds * 0.3).toInt()
            val threshold20 = (timeoutSeconds * 0.2).toInt()

            var hasPlayed30Warning = false

            for (secondsRemaining in timeoutSeconds downTo 1) {
                if (actor is PlayerBattleActor) {
                    actor.entity?.let { player ->
                        val actionBarText = when {
                            secondsRemaining <= threshold20 -> {
                                SoundUtil.playSound(player, soundConfig.battle.turnTimer20Percent)
                                LangService.getText("turn_timer_critical", "{timer_seconds}" to secondsRemaining.toString())
                            }
                            secondsRemaining <= threshold30 -> {
                                if (!hasPlayed30Warning) {
                                    hasPlayed30Warning = true
                                    SoundUtil.playSound(player, soundConfig.battle.turnTimer30Percent)
                                }
                                LangService.getText("turn_timer_urgent", "{timer_seconds}" to secondsRemaining.toString())
                            }
                            secondsRemaining <= threshold50 -> {
                                LangService.getText("turn_timer_warning", "{timer_seconds}" to secondsRemaining.toString())
                            }
                            else -> {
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

    fun cancelTimer(battleId: UUID, actorUuid: UUID) {
        activeTimers[battleId]?.remove(actorUuid)?.cancel()
        turnStartTimes[battleId]?.remove(actorUuid)
        sendingActionBar[battleId]?.remove(actorUuid)
        if (!autoSelecting) {
            autoSelectAttempts.remove(actorUuid)
            if (PlayerTimerService.isActive(battleId)) {
                PlayerTimerService.onTurnEnd(battleId, actorUuid)
            }
        }

        ServiceLocator.server?.playerManager?.playerList?.find { it.uuid == actorUuid }
            ?.sendMessage(Text.literal(""), true)
    }

    fun getRemainingTime(battleId: UUID, actorUuid: UUID, maxSeconds: Int): Int {
        val startTime = turnStartTimes[battleId]?.get(actorUuid) ?: return 0
        val elapsed = (System.currentTimeMillis() - startTime) / 1000
        return maxOf(0, maxSeconds - elapsed.toInt())
    }

    fun isSendingActionBar(battleId: UUID, actorUuid: UUID): Boolean {
        return sendingActionBar[battleId]?.contains(actorUuid) == true
    }

    fun cleanupBattle(battleId: UUID) {
        activeTimers.remove(battleId)?.values?.forEach { it.cancel() }
        turnStartTimes.remove(battleId)?.keys?.forEach { actorUuid ->
            autoSelectAttempts.remove(actorUuid)
        }
        battleParticipants.remove(battleId)?.forEach { actorUuid ->
            autoSelectAttempts.remove(actorUuid)
        }
        sendingActionBar.remove(battleId)?.clear()
        PlayerTimerService.stopTimer(battleId)
    }

    fun shutdown() {
        timerScope.cancel()
        activeTimers.clear()
        turnStartTimes.clear()
        autoSelectAttempts.clear()
        sendingActionBar.clear()
        battleParticipants.clear()
    }

    private fun onTimeout(battleId: UUID, actor: BattleActor) {
        ServiceLocator.server?.execute {
            if (!actor.mustChoose) {
                activeTimers[battleId]?.remove(actor.uuid)
                turnStartTimes[battleId]?.remove(actor.uuid)
                sendingActionBar[battleId]?.remove(actor.uuid)
                return@execute
            }

            if (actor is PlayerBattleActor) {
                actor.entity?.sendMessage(LangService.getText("turn_timeout_message"), false)
            }
            autoSelectMove(actor)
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
        // Force switch must be answered even while wait is set (double KO).
        if (request.wait && !request.forceSwitch.any { it }) return

        val responses = mutableListOf<ShowdownActionResponse>()

        // In doubles, track selections so the same Pokemon isn't switched in twice.
        val selectedSwitchUuids = mutableSetOf<UUID>()

        // Rotation counter across turns; cycled so switch-in restrictions don't stall forever.
        val attemptCount = autoSelectAttempts.compute(actor.uuid) { _, v ->
            val newVal = (v ?: 0) + 1
            if (newVal > 1000) 1 else newVal
        } ?: 1

        for (i in actor.activePokemon.indices) {
            val battlePokemon = actor.activePokemon[i]
            val mustSwitch = request.forceSwitch.getOrNull(i) ?: false

            if (mustSwitch) {
                val available = actor.pokemonList.filter { pokemon ->
                    pokemon.health > 0 &&
                    !actor.getSide().activePokemon.any { it.battlePokemon?.uuid == pokemon.uuid } &&
                    pokemon.uuid !in selectedSwitchUuids
                }
                if (available.isNotEmpty()) {
                    if (attemptCount > available.size) {
                        logger.warn("All ${available.size} available Pokemon rejected for actor ${actor.uuid} after $attemptCount attempts, sending Pass")
                        responses.add(PassActionResponse)
                    } else {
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

            val selectedMove = moveset.moves.firstOrNull { move -> move.canBeUsed() }

            if (selectedMove != null) {
                var targetPnx: String? = null
                val targets = selectedMove.getTargets(battlePokemon)
                if (!targets.isNullOrEmpty()) {
                    val target = targets.firstOrNull { it is ActiveBattlePokemon && !it.isAllied(battlePokemon) }
                        ?: targets.firstOrNull { it is ActiveBattlePokemon }
                    targetPnx = (target as? ActiveBattlePokemon)?.getPNX()
                }
                responses.add(MoveActionResponse(selectedMove.id, targetPnx, null))
            } else {
                val struggle = moveset.moves.firstOrNull { it.id.equals("struggle", ignoreCase = true) }
                if (struggle != null) {
                    responses.add(MoveActionResponse(struggle.id, null, null))
                } else {
                    responses.add(PassActionResponse)
                }
            }
        }

        autoSelecting = true
        try {
            actor.setActionResponses(responses)
        } catch (e: Exception) {
            logger.warn("Failed to auto-select move for actor ${actor.uuid}: ${e.message}")
        } finally {
            autoSelecting = false
        }

        // Full Pass typically means double-KO; Cobblemon may not fire BATTLE_VICTORY, so detect it here.
        if (responses.all { it is PassActionResponse }) {
            checkTotalKnockout(actor)
        }
    }

    private fun buildCombinedActionBar(battleId: UUID, actor: BattleActor, turnText: Text): Text {
        val result = Text.empty().append(turnText)

        if (!BattleTimerService.isBossBarMode(battleId)) {
            val battleRemaining = BattleTimerService.getRemainingSeconds(battleId)
            if (battleRemaining > 0) {
                val color = when {
                    battleRemaining <= 30 -> "<#FF5555>"
                    battleRemaining <= 60 -> "<#FFAA00>"
                    else -> "<#FFFF55>"
                }
                val minutes = battleRemaining / 60
                val seconds = battleRemaining % 60
                val timeStr = if (minutes > 0) "${minutes}:${seconds.toString().padStart(2, '0')}" else "${seconds}s"
                result.append(LangService.getText("battle_timer_actionbar_segment", "{timer_time}" to "${color}$timeStr"))
            }
        }

        if (PlayerTimerService.isActive(battleId) && actor is PlayerBattleActor) {
            val mySeconds = PlayerTimerService.getRemainingSeconds(battleId, actor.uuid)
            val otherUuid = PlayerTimerService.getOtherPlayerUuid(battleId, actor.uuid)
            if (otherUuid != null) {
                val otherSeconds = PlayerTimerService.getRemainingSeconds(battleId, otherUuid)
                result.append(LangService.getText("player_timer_actionbar_segment",
                    "{my_time}" to formatPlayerTime(mySeconds),
                    "{opp_time}" to formatPlayerTime(otherSeconds)))
            }
        }

        return result
    }

    private fun formatPlayerTime(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        val timeStr = "${m}:${s.toString().padStart(2, '0')}"
        return when {
            seconds <= 10 -> "<#FF5555>$timeStr"
            seconds <= 30 -> "<#FFAA00>$timeStr"
            else -> "<#7CFC8E>$timeStr"
        }
    }

    // Force-end the match as a draw on double KO (Cobblemon may not fire BATTLE_VICTORY here).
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
