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

    /**
     * Generation token per (battle, actor). A timeout closure only acts if its generation is still
     * the CURRENT one — a coroutine cancelled after its final delay() can still enqueue its
     * server.execute closure, and without this guard that stale closure removed a NEWER timer's map
     * entries (orphaning its Job) and double-fired PlayerTimerService.onTurnEnd.
     */
    private val timerGeneration = ConcurrentHashMap<UUID, MutableMap<UUID, Long>>()
    private val generationCounter = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * First-seen timestamps for actors observed in the Showdown [Invalid choice] DEAD STATE
     * (mustChoose=true, request=null — see [watchdogSweep]). Keyed "battleId:actorUuid".
     */
    private val deadStateFirstSeen = ConcurrentHashMap<String, Long>()
    // Reaper (audit #6): primera vez que un match InProgress aparece SIN su battle en el registro.
    private val orphanFirstSeen = ConcurrentHashMap<UUID, Long>()

    /**
     * Timeouts whose countdown already finished and whose [onTimeout] closure is queued on the
     * server thread but has NOT run yet. Keyed "battleId:actorUuid" → enqueue timestamp.
     *
     * Without this the sweep could land inside that window and see exactly what a freeze looks like
     * (job present but not active, map entries still there, actor still owing a choice), so it
     * cleaned the entries and re-armed — which bumped the generation and made the queued closure
     * abort on its stale-generation guard. Net effect: the timeout silently never fired and the
     * player got a fresh full turn timer instead of an auto-selected move. Observed in production
     * (Kalos 05-ago 01:00:32: "Stale/dead timer entries" + "Turn timer was NOT running" back to
     * back with no Showdown error anywhere near them).
     */
    private val pendingTimeouts = ConcurrentHashMap<String, Long>()

    /**
     * v2.0.90 · Turnos que YA contestó el reloj, por "battleId:actorUuid".
     *
     * Reporte del staff: *"cuando estan en el cambio de pokemon y cambian justo antes de que se
     * acabe el tiempo se bugea la partida"*. Medido en el log de Kanto (20-sept 20:45): la batalla
     * se queda con `turn=8 dispatches=0`, los dos actores con `mustChoose=false` y `request=null`,
     * el watchdog repone el gate tres veces sin efecto y el combate acaba en EMPATE sin ELO.
     *
     * La carrera, con las dos tareas en el hilo del servidor y en este orden:
     *   1. vence el reloj y [autoSelectMove] pasa su guardia (`mustChoose` todavia true) y manda
     *      `default` con [submitDefaults]; Cobblemon lo acepta y baja `mustChoose`
     *   2. llega el paquete del cambio que el jugador pulso 100 ms antes
     *   3. `BattleActor.setActionResponses` **no tiene guardia de `mustChoose` y ANADE** a
     *      `responses` (asi esta documentado en [autoSelectMove]): el mismo request recibe dos
     *      elecciones
     *   4. Showdown rechaza la segunda, la lambda de salida del Pokemon revienta y el
     *      `switchFuture` del post-KO se queda sin completar → el gate `dispatchResult` no vuelve a
     *      abrirse y `tick()` sale en cada tick: exactamente el estado medido
     *
     * La guardia del paso 1 no puede cerrar esto, porque en su instante el jugador aun no habia
     * contestado. Hay que cerrarlo en el paso 3: este mapa deja constancia de que el reloj ya
     * contesto por ese actor y [BattleActorMixin] rechaza la eleccion tardia con
     * `IllegalActionChoiceException`, la unica via de rechazo de la que Cobblemon se recupera
     * limpiamente. Se limpia al armar el turno siguiente, asi que no puede bloquear una eleccion
     * legitima.
     */
    private val respondioElReloj = ConcurrentHashMap<String, Long>()

    /**
     * The last request each actor was asked to answer, keyed "battleId:actorUuid". Cobblemon nulls
     * `actor.request` as soon as a choice is written, so after a rejected choice ([Invalid choice] →
     * mustChoose=true, request=null) or a stall this is the only record of what Showdown is still
     * waiting for. It decides whether a recovery may use `default` (move request) or must name a
     * switch-in explicitly (switch request — `default` there crashes Showdown, see [SafeAutoChoice]).
     */
    private val lastRequests = ConcurrentHashMap<String, ShowdownActionRequest>()

    /**
     * True while the server itself is submitting a timed-out actor's choice. BattleActorMixin's
     * "choice accepted" hook cannot tell that apart from a real player choice, and it used to reset
     * the AFK streak on every auto-select — so the streak never went past 1 and the
     * "N turns in a row" rule could never fire. The mixin skips its player bookkeeping while set.
     */
    private val autoSubmitting = ThreadLocal.withInitial { false }

    @JvmStatic
    fun isAutoSubmitting(): Boolean = autoSubmitting.get()

    /** true si el reloj ya mando la accion por defecto de este actor en el turno en curso. */
    @JvmStatic
    fun yaRespondioElReloj(battleId: UUID, actorUuid: UUID): Boolean =
        respondioElReloj.containsKey("$battleId:$actorUuid")

    /**
     * STALL DETECTOR state, keyed by battleId: last observed progress signature, when it was first
     * seen unchanged, and how many nudges we have already written.
     *
     * Every other safety net in this file reacts to an actor that OWES a choice. A battle where
     * Showdown simply stopped advancing while NOBODY owes anything is invisible to all of them:
     * no turn timer is armed, so the per-player chess clock is frozen too (it only ticks between
     * onTurnStart/onTurnEnd), and the match stays registered — which blocks BOTH players from
     * queueing again until one of them forfeits. Reported in-game on Kalos 2026-08-05, and it left
     * no trace whatsoever in any log: no dead state, no watchdog line, no error.
     */
    private val stallSignature = ConcurrentHashMap<UUID, Int>()
    private val stallFirstSeen = ConcurrentHashMap<UUID, Long>()
    private val stallNudges = ConcurrentHashMap<UUID, Int>()

    /**
     * AFK accounting, keyed "battleId:actorUuid": turns let expire in a row, turns let expire in
     * total, and seconds of accumulated silence.
     *
     * Auto-selecting "default" on a timeout keeps the battle moving, which is right — but on its own
     * it makes NOT playing free. A player who is ahead on damage can stop choosing, let the server
     * play for him, and ride the match clock to a HP-based win. That is the exact abuse reported
     * in-game. Three counters instead of one because each catches a different shape of it:
     *  - the streak catches the pure AFK,
     *  - the total catches "burn one, play one", which resets any streak-only counter forever,
     *  - the silence floor stops a burst of forced-switch screens (25s each) from ejecting someone
     *    who is simply being KO'd repeatedly, or a player on a bad connection.
     */
    private val afkStreak = ConcurrentHashMap<String, Int>()
    private val afkTotal = ConcurrentHashMap<String, Int>()
    private val afkSilence = ConcurrentHashMap<String, Int>()

    /**
     * How long a tracked battle may show zero progress, with nobody owing a choice, before we treat
     * it as stalled. Generous on purpose: Cobblemon dispatches animations and waits between turns,
     * but no legitimate inter-turn gap runs for 30s while no actor has mustChoose set.
     */
    private const val STALL_GRACE_MS = 15_000L

    /**
     * Gap between recovery attempts once a stall is confirmed. Deliberately shorter than the
     * detection window: measured on 2026-08-18, players give up and disconnect roughly 40s into a
     * frozen battle, which closed the match as DISCONNECT before the old 30s+3x30s escalation ever
     * finished. The recovery has to land before the human quits, or it may as well not exist.
     */
    private const val STALL_RETRY_MS = 10_000L

    /** Recovery attempts before resolving the match on standing. */
    private const val STALL_MAX_NUDGES = 3

    /**
     * How long a queued timeout closure may stay pending before the watchdog stops honouring it.
     * The closure normally runs on the very next tick; this only exists so a closure that can never
     * run (server stopping) cannot blind the watchdog for that actor forever.
     */
    private const val PENDING_TIMEOUT_GRACE_MS = 3_000L

    private val soundConfig get() = ServiceLocator.config.sounds

    /**
     * Start a turn timer for a battle actor.
     */
    fun startTimer(battleId: UUID, actor: BattleActor, timeoutSeconds: Int) {
        cancelTimer(battleId, actor.uuid, creditIncrement = false)
        // v2.0.90 · turno nuevo: el reloj vuelve a no haber contestado, asi que la proxima eleccion
        // de este jugador es legitima y no se le puede rechazar. Ver [respondioElReloj].
        respondioElReloj.remove("$battleId:${actor.uuid}")
        actor.request?.let { lastRequests["$battleId:${actor.uuid}"] = it }

        val generation = generationCounter.incrementAndGet()
        timerGeneration.computeIfAbsent(battleId) { ConcurrentHashMap() }[actor.uuid] = generation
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
                // Display work is wrapped so a transient exception (entity lookup, lang, sound) can
                // NEVER kill this coroutine — a silently-dead timer left stale map entries that
                // permanently blinded the watchdog for this actor (frozen battle with no safety net).
                try {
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
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.debug("Turn timer display error (ignored): ${e.message}")
                }
                delay(1000L)
            }

            onTimeout(battleId, actor, generation, timeoutSeconds)
        }

        activeTimers.computeIfAbsent(battleId) { ConcurrentHashMap() }[actor.uuid] = job
    }

    /**
     * Cancel a turn timer when player manually acts.
     */
    @JvmOverloads
    fun cancelTimer(battleId: UUID, actorUuid: UUID, creditIncrement: Boolean = true) {
        activeTimers[battleId]?.remove(actorUuid)?.cancel()
        turnStartTimes[battleId]?.remove(actorUuid)
        sendingActionBar[battleId]?.remove(actorUuid)
        // Invalidate the generation so an already-enqueued timeout closure of THIS timer aborts.
        timerGeneration[battleId]?.remove(actorUuid)
        // Drop any in-flight timeout claim: its closure will abort on the generation guard anyway,
        // and leaving the key behind would make the watchdog skip a genuinely un-armed actor.
        pendingTimeouts.remove("$battleId:$actorUuid")

        // Notify player timer service that the turn ended (adds increment). Only for a real end of
        // turn: a RE-ARM (startTimer -> here, e.g. a watchdog re-arm or a restored request) must
        // not refund thinking time for a move that was never made.
        if (creditIncrement && PlayerTimerService.isActive(battleId)) {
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
        turnStartTimes.remove(battleId)
        sendingActionBar.remove(battleId)?.clear()
        timerGeneration.remove(battleId)
        deadStateFirstSeen.keys.removeIf { it.startsWith("$battleId:") }
        pendingTimeouts.keys.removeIf { it.startsWith("$battleId:") }
        respondioElReloj.keys.removeIf { it.startsWith("$battleId:") }
        lastRequests.keys.removeIf { it.startsWith("$battleId:") }
        afkStreak.keys.removeIf { it.startsWith("$battleId:") }
        afkTotal.keys.removeIf { it.startsWith("$battleId:") }
        afkSilence.keys.removeIf { it.startsWith("$battleId:") }
        clearStall(battleId)
        // Clean up player timers
        PlayerTimerService.stopTimer(battleId)
    }

    /** True if a turn timer is currently running (turn start recorded) for this actor. */
    fun hasActiveTimer(battleId: UUID, actorUuid: UUID): Boolean {
        return turnStartTimes[battleId]?.containsKey(actorUuid) == true
    }

    /**
     * FREEZE BACKSTOP. Sweeps every tracked in-progress battle and, for any player actor that has a
     * PENDING choice request (request != null) but no running turn timer, arms the timer now. This
     * is the definitive safety net for the arming mixin missing a turn — e.g. the start-of-battle
     * tracking race (turn 1 fires before MatchState.InProgress is set) or any future gap. Must run
     * on the server tick thread (reads live Cobblemon battle state).
     */
    /** How long the [Invalid choice] dead state must persist before we force-recover (ms). */
    private const val DEAD_STATE_GRACE_MS = 6_000L

    /**
     * Cuanto debe faltar el battle de un match InProgress antes de cerrarlo como empate (ms).
     * >5s a proposito: un endMatch legitimo en vuelo tarda >5s por los delay() del EndHandler,
     * asi que no queremos pisarlo.
     */
    private const val ORPHAN_GRACE_MS = 10_000L

    fun watchdogSweep() {
        val matches = ServiceLocator.battleStateManager.getAllMatches()
        for (match in matches) {
            val state = match.state
            if (state !is com.gashi.cobbleranked.core.model.match.MatchState.InProgress) continue
            // Its result is already being applied; nothing here may act on it any more.
            if (ServiceLocator.battleCoordinator.isEnding(match.id)) continue
            val battle = com.cobblemon.mod.common.battles.BattleRegistry.getBattle(state.battleId)
            if (battle == null) {
                // REAPER (audit #6): match InProgress cuyo battle YA NO existe en el registro. Antes
                // era un `continue` mudo -> el match quedaba ZOMBI para siempre (ambos jugadores
                // bloqueados para encolar, arena ocupada, restriccion ARENA activa) y solo se "curaba"
                // cuando alguien se desconectaba y se comia una derrota ranked. Disparadores reales:
                // una excepcion en PokemonBattle.tick() cierra la batalla sin publicar
                // BattleVictoryEvent, o un /forceend. Damos ORPHAN_GRACE_MS de gracia por si hay un
                // endMatch legitimo en vuelo; pasado el plazo, cerramos como EMPATE (listas vacias ->
                // handleDraw, sin ELO). endMatch es idempotente (endingMatches), asi que reintentar
                // en ticks consecutivos es inofensivo.
                val since = orphanFirstSeen.putIfAbsent(match.id, System.currentTimeMillis())
                if (since != null && System.currentTimeMillis() - since >= ORPHAN_GRACE_MS) {
                    orphanFirstSeen.remove(match.id)
                    logger.error("[Watchdog] Match ${match.id} lleva >${ORPHAN_GRACE_MS / 1000}s en InProgress sin battle en el registro — cerrando como empate (sin ELO) para desatascar.")
                    // 2.4.12 · Telemetry stores BATTLE_GONE (the game keeps ADMIN_CANCEL: no ELO).
                    ServiceLocator.battleCoordinator.closeMatch(
                        match.id,
                        com.gashi.cobbleranked.core.model.match.MatchResult(
                            emptyList(),
                            emptyList(),
                            com.gashi.cobbleranked.core.model.match.EndReason.ADMIN_CANCEL
                        ),
                        telemetryReason = com.gashi.cobbleranked.feature.telemetry.TelemetryEndReason.BATTLE_GONE
                    )
                }
                continue
            }
            orphanFirstSeen.remove(match.id)
            if (endIfShowdownTied(match.id, state.battleId, battle)) continue
            for (actor in battle.actors) {
                if (actor !is PlayerBattleActor) continue
                val deadKey = "${state.battleId}:${actor.uuid}"

                // mustChoose is the authoritative "owes a choice" flag. `request` alone is NOT
                // enough: it stays non-null after this actor picks (until the whole side flushes),
                // so guarding on request alone re-armed GHOST timers for players who had already
                // moved — whose timeout could double-submit and freeze the battle.
                if (!actor.mustChoose) {
                    deadStateFirstSeen.remove(deadKey)
                    continue
                }

                // ---- [Invalid choice] DEAD-STATE RECOVERY (the unrecoverable freeze) ----
                // When Showdown rejects an already-flushed choice, Cobblemon's ErrorInstruction sets
                // mustChoose=true but request stays null (it was nulled at writeShowdownResponse) and
                // only a BattleMadeInvalidChoicePacket is sent. In that state: the arming mixin never
                // fires (wrong packet), this watchdog's request!=null branch never matches, and even
                // the PLAYER's own re-choice is silently dropped (setActionResponses returns early on
                // request==null — verified in 1.7.3 bytecode). The battle is permanently frozen for
                // BOTH players unless we act: write a raw Showdown "default" for this side, which is
                // always legal and forces the battle to advance.
                if (actor.request == null) {
                    val firstSeen = deadStateFirstSeen.putIfAbsent(deadKey, System.currentTimeMillis())
                    if (firstSeen != null && System.currentTimeMillis() - firstSeen >= DEAD_STATE_GRACE_MS) {
                        deadStateFirstSeen.remove(deadKey)
                        recoverDeadState(battle, actor, state.battleId)
                    }
                    continue
                }
                deadStateFirstSeen.remove(deadKey)

                // ---- a timeout for this actor is already in flight ----
                // Its closure is queued on this very thread and will auto-select on the next tick.
                // Re-arming here would bump the generation and make that closure abort, silently
                // handing the player a brand-new full turn timer instead of the auto-selected move.
                val pendingAt = pendingTimeouts[deadKey]
                if (pendingAt != null) {
                    if (System.currentTimeMillis() - pendingAt < PENDING_TIMEOUT_GRACE_MS) continue
                    // Older than the grace window: the closure can no longer be trusted to run
                    // (server stopping, executor drained). Drop the claim and fall through to the
                    // normal arming path so the actor is never left without a timer.
                    pendingTimeouts.remove(deadKey)
                }

                // ---- normal arming: pending request but no LIVE timer ----
                // Job liveness (not just map presence): a timer coroutine killed by an exception
                // leaves stale map entries that would otherwise blind this watchdog forever.
                val existingJob = activeTimers[state.battleId]?.get(actor.uuid)
                if (existingJob?.isActive == true) continue
                if (existingJob != null || hasActiveTimer(state.battleId, actor.uuid)) {
                    logger.warn("[Watchdog] Stale/dead timer entries for actor ${actor.uuid} in battle ${state.battleId} — cleaning and re-arming")
                    activeTimers[state.battleId]?.remove(actor.uuid)
                    turnStartTimes[state.battleId]?.remove(actor.uuid)
                    sendingActionBar[state.battleId]?.remove(actor.uuid)
                    timerGeneration[state.battleId]?.remove(actor.uuid)
                }
                // Mirror the mixin's forced-switch shortening on re-arm — otherwise a watchdog re-arm
                // would revert a forced-switch screen back to the long turn timer. actor.request is
                // non-null here (the dead-state branch above already `continue`d on request == null).
                val forcedSwitch = actor.request?.forceSwitch?.any { it } == true
                val timeout = resolveTurnTimeout(match, forced = forcedSwitch)
                logger.warn("[Watchdog] Turn timer was NOT running for actor ${actor.uuid} in battle ${state.battleId} with a pending request — arming now (freeze backstop)")
                startTimer(state.battleId, actor, timeout)
            }

            // Battle-level net for the "nobody owes anything and nothing moves" state that every
            // per-actor branch above is blind to. See [stallSignature].
            checkForStall(match.id, state.battleId, battle)
        }
    }

    /**
     * A REAL draw. Showdown ends a battle as a tie with a bare `|tie` line (both sides out of
     * Pokemon with no faint data, Endless Battle Clause, `>forcetie`). Cobblemon's interpreter has
     * parsers for `win` but not for `tie`, so nothing fires: no BATTLE_VICTORY, the battle is never
     * ended, and before this check the match sat frozen until the stall detector closed it ~45s
     * later as an "engine hang". Here it closes at once, as what it is.
     */
    private fun endIfShowdownTied(
        matchId: UUID,
        battleId: UUID,
        battle: com.cobblemon.mod.common.api.battles.model.PokemonBattle
    ): Boolean {
        if (battle.ended) return false
        val tied = try {
            battle.showdownMessages.takeLast(3).any { message ->
                message.lineSequence().any { it == "|tie" || it.startsWith("|tie|") }
            }
        } catch (e: Exception) {
            false
        }
        if (!tied) return false

        val hpRemaining = mutableMapOf<UUID, Int>()
        val faintedCounts = mutableMapOf<UUID, Int>()
        for (actor in battle.actors) {
            val uuid = actor.getPlayerUUIDs().firstOrNull() ?: continue
            hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
            // MatchResult.faintedCounts = opponent Pokemon this player defeated.
            faintedCounts[uuid] = battle.actors.filter { it !== actor }
                .sumOf { other -> other.pokemonList.count { it.health <= 0 } }
        }
        logger.info("[Watchdog] Showdown declared a tie in battle $battleId (match $matchId) — closing as a draw.")
        clearStall(battleId)
        ServiceLocator.battleCoordinator.endMatch(
            matchId,
            MatchResult(
                winnerUuids = emptyList(),
                loserUuids = emptyList(),
                reason = EndReason.DRAW,
                faintedCounts = faintedCounts,
                hpRemaining = hpRemaining,
                turnCount = battle.turn
            )
        )
        return true
    }

    /**
     * [Invalid choice] dead state: Showdown rejected the choice that Cobblemon already flushed, so
     * Cobblemon set mustChoose=true but left request=null, and every re-choice from the client is
     * dropped. Showdown is still waiting for an answer to the SAME request (a rejected choice does
     * not advance it), so we hand that request back to Cobblemon and to the client: the player can
     * choose again, and the MakeChoice packet re-arms the turn timer through PlayerBattleActorMixin.
     *
     * Only without a remembered request do we fall back to a raw write, and even then never a bare
     * `default` for a switch request (see [SafeAutoChoice]).
     */
    private fun recoverDeadState(
        battle: com.cobblemon.mod.common.api.battles.model.PokemonBattle,
        actor: BattleActor,
        battleId: UUID
    ) {
        val remembered = lastRequests["$battleId:${actor.uuid}"]
        try {
            if (remembered != null) {
                logger.error(
                    "[Watchdog] DEAD STATE (mustChoose=true, request=null) for ${actor.uuid} in battle $battleId — " +
                        "Showdown rejected a choice. Restoring the pending request (forceSwitch=${remembered.forceSwitch}) so it can be answered again."
                )
                actor.request = remembered
                actor.responses.clear()
                actor.sendUpdate(com.cobblemon.mod.common.net.messages.client.battle.BattleQueueRequestPacket(remembered))
                actor.sendUpdate(com.cobblemon.mod.common.net.messages.client.battle.BattleMakeChoicePacket())
                return
            }
            val line = SafeAutoChoice.rawLine(actor.showdownId, null)
            logger.error("[Watchdog] DEAD STATE for ${actor.uuid} in battle $battleId with no remembered request — writing '$line'")
            battle.writeShowdownAction(line!!)
        } catch (e: Exception) {
            logger.error("[Watchdog] Dead-state recovery FAILED for ${actor.uuid} — force-ending match to avoid a permanent freeze", e)
            forceEndForStall(actor, com.gashi.cobbleranked.feature.telemetry.TelemetryEndReason.RECOVERY_FAIL)
        }
    }

    /**
     * Detect and break a battle that has stopped advancing while no actor owes a choice.
     *
     * Deliberately conservative: a battle mid-turn is NOT stalled (someone owes a choice and the
     * turn timer resolves it), so we only look at battles where nothing is pending AND no timer is
     * armed. On detection we write Showdown's raw "default" for every side — always legal, and the
     * same lever the dead-state recovery already pulls. If [STALL_MAX_NUDGES] rounds do not move
     * it, the match is closed as a DRAW with no ELO: a server-side stall must never cost a player
     * rating, and freeing both from the queue matters more than salvaging the game.
     */
    private fun checkForStall(
        matchId: UUID,
        battleId: UUID,
        battle: com.cobblemon.mod.common.api.battles.model.PokemonBattle
    ) {
        val anyoneChoosing = battle.actors.any { it.mustChoose }
        val anyTimerArmed = battle.actors.any { hasActiveTimer(battleId, it.uuid) }
        if (anyoneChoosing || anyTimerArmed) {
            clearStall(battleId)
            return
        }

        val signature = progressSignature(battle)
        val now = System.currentTimeMillis()
        if (stallSignature.put(battleId, signature) != signature) {
            // Something moved (turn, dispatch queue, HP, or a request appeared) — restart the clock.
            stallFirstSeen[battleId] = now
            stallNudges.remove(battleId)
            return
        }

        val since = stallFirstSeen.putIfAbsent(battleId, now) ?: return
        val alreadyNudged = (stallNudges[battleId] ?: 0) > 0
        if (now - since < (if (alreadyNudged) STALL_RETRY_MS else STALL_GRACE_MS)) return
        stallFirstSeen[battleId] = now

        val nudge = (stallNudges[battleId] ?: 0) + 1
        stallNudges[battleId] = nudge

        // 2.1.18 · SCShowdownNode (1.0.17+) bounds a stuck switch animation by itself, but deliberately keeps the gate
        // closed when Cobblemon's swap never finished (it threw half-way, or the recall never ended): reopening it
        // would continue with server, client and Showdown disagreeing on the active Pokémon. Respect that and go
        // straight to the no-rating close below instead of nudging.
        val engineUnsafe = battle.dispatchResult is com.cobblemon.mod.common.battles.dispatch.UntilDispatch &&
            SwitchSafety.unsafeToReopen(battleId)
        if (engineUnsafe) {
            logger.error(
                "[Watchdog] STALL en battle $battleId (match $matchId): el cambio quedo a medias en el motor " +
                    "(SCShowdownNode); no se reabre. Estado: ${describeBattle(battle)}"
            )
        }

        if (nudge <= STALL_MAX_NUDGES && !engineUnsafe) {
            logger.error(
                "[Watchdog] STALL detected in battle $battleId (match $matchId): no progress for " +
                    "${STALL_GRACE_MS / 1000}s and no actor owes a choice — both players are stuck and " +
                    "blocked from queueing. Nudge $nudge/$STALL_MAX_NUDGES. Estado: ${describeBattle(battle)}"
            )
            // ROOT CAUSE, read off the 1.7.3 bytecode:
            //
            //   PokemonBattle.tick()  @2  getfield dispatchResult
            //                         @5  DispatchResult.canProceed()
            //                         @10 ifeq 46          <- leaves the drain loop
            //                         @14 dispatches.poll()
            //
            // The loop is gated by the dispatchResult FIELD, not by the queue. A post-KO switch
            // parks an UntilDispatch there whose condition is `switchFuture.isDone()`
            // (BattleActor.createEntitySwitch), and UntilDispatch.canProceed() is a bare
            // condition.invoke() with NO timeout. That future is created by hand and the derived
            // thenApply chain is discarded, so any exception inside the send-out lambda leaves it
            // never-completed rather than completed-exceptionally: the gate stays shut forever,
            // tick() bails at offset 10 on every single tick, and the battle is frozen with the
            // queue intact and nobody owing a choice — exactly the four facts we measured.
            //
            // Reposing the gate is therefore the ONLY lever that resumes the battle. Note what we
            // deliberately do NOT do: the previous attempt cleared `dispatches`, which cannot help
            // (tick never reaches the poll) and is destructive, since the queue holds the pending
            // |request| instruction the battle still needs.
            val gateWasParked = battle.dispatchResult is com.cobblemon.mod.common.battles.dispatch.UntilDispatch
            try {
                battle.dispatchResult = com.cobblemon.mod.common.battles.dispatch.GO
                logger.error("[Watchdog] STALL: gate dispatchResult repuesto a GO en battle $battleId")
            } catch (e: Exception) {
                logger.error("[Watchdog] STALL: no se pudo reponer el gate: ${e.message}")
            }
            // 2.1.18 · Players reported "after a switch it hangs, and when it comes back it picks for
            // me and won't let me choose". Measured 10-11 on Kanto: the gate was parked on a switch
            // animation with BOTH actors still holding an undelivered request (request=set,
            // mustChoose=false). Reopening the gate is enough — the queued request reaches the
            // player on the next tick — but the loop below then wrote a choice for each of them from
            // [lastRequests], i.e. the server played their turn (and once a stale switch to an
            // already fainted Pokémon). So: after reopening a parked gate, wait one more round
            // before writing anything, and never write for an actor whose request Cobblemon still
            // holds: that request is the player's to answer, with his normal turn timer.
            if (gateWasParked && nudge == 1) {
                logger.warn("[Watchdog] STALL en battle $battleId: gate de animacion reabierto, sin elegir por nadie")
                return
            }
            // Never a bare `default` towards a side whose last request was a switch: that is the
            // input that crashes Showdown in the first place (see [SafeAutoChoice]).
            for (actor in battle.actors) {
                if (actor.request != null) continue
                try {
                    val line = SafeAutoChoice.rawLine(actor.showdownId, lastRequests["$battleId:${actor.uuid}"])
                    if (line != null) battle.writeShowdownAction(line)
                } catch (e: Exception) {
                    logger.error("[Watchdog] STALL nudge failed for ${actor.showdownId} in battle $battleId: ${e.message}")
                }
            }
            return
        }

        // DRAW, no ELO for anybody. This is a deliberate reversal of the standing-based resolution
        // briefly shipped in 2.0.86/2.0.87, which was a mistake of mine.
        //
        // Ranking by alive Pokémon and HP% looks fair, but alive/HP is precisely the metric an
        // abuser maximises BEFORE he stops playing, so it turned a provoked engine hang into
        // "I am ahead → I jam the battle → I bank a full ranked win in ~45s" — ten times faster
        // than waiting out the 15-minute clock, and the mirror image of the exploit we are trying
        // to close.
        //
        // The governing rule: a state the mod cannot attribute must never hand out rating. Here we
        // reached the point where the engine is hung and nobody owes a choice — we genuinely cannot
        // tell who caused it, so nobody gains and nobody loses. Deliberate AFK is punished by the
        // AFK detector and the personal clock, both of which CAN attribute blame.
        val hpRemaining = mutableMapOf<UUID, Int>()
        val faintedCounts = mutableMapOf<UUID, Int>()
        for (actor in battle.actors) {
            val uuid = actor.getPlayerUUIDs().firstOrNull() ?: continue
            hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
            faintedCounts[uuid] = actor.pokemonList.count { it.health <= 0 }
        }

        logger.error(
            "[Watchdog] STALL en battle $battleId (match $matchId) sobrevivio a $STALL_MAX_NUDGES intentos — " +
                "cerrando como EMPATE sin ELO (el mod no puede atribuir un cuelgue del motor). " +
                "Estado: ${describeBattle(battle)}"
        )
        clearStall(battleId)
        // 2.4.12 · Telemetry stores ENGINE_STALL (the game keeps ADMIN_CANCEL: no ELO).
        ServiceLocator.battleCoordinator.closeMatch(
            matchId,
            MatchResult(
                winnerUuids = emptyList(),
                loserUuids = emptyList(),
                reason = EndReason.ADMIN_CANCEL,
                faintedCounts = faintedCounts,
                hpRemaining = hpRemaining
            ),
            telemetryReason = com.gashi.cobbleranked.feature.telemetry.TelemetryEndReason.ENGINE_STALL
        )
    }

    /**
     * Anything that changes while a battle is genuinely advancing: the turn counter, the pending
     * dispatch queue (animations/waits drain it), each actor's choice state, and total HP so mid-turn
     * damage counts as progress too.
     */
    private fun progressSignature(battle: com.cobblemon.mod.common.api.battles.model.PokemonBattle): Int {
        var sig = battle.turn * 31 + battle.dispatches.size
        for (actor in battle.actors) {
            sig = sig * 31 + if (actor.mustChoose) 1 else 0
            sig = sig * 31 + (actor.request?.let { System.identityHashCode(it) } ?: 0)
            sig = sig * 31 + actor.pokemonList.sumOf { it.health }
        }
        return sig
    }

    /**
     * Internal battle state at stall time. Without this the log can say a battle froze but not WHAT
     * is stuck, which is exactly the wall hit on 2026-08-18: the nudges failed and there was no way
     * to tell whether the dispatch queue, a request, or the actors were the problem.
     */
    private fun describeBattle(battle: com.cobblemon.mod.common.api.battles.model.PokemonBattle): String {
        return try {
            val actors = battle.actors.joinToString("; ") { a ->
                "${a.showdownId}(mustChoose=${a.mustChoose}, request=${if (a.request == null) "null" else "set"}, " +
                    "active=${a.activePokemon.size}, vivos=${a.pokemonList.count { it.health > 0 }})"
            }
            // dispatchResult is the gate tick() checks; its CLASS is what tells us whether we are
            // parked on an UntilDispatch. Never call canProceed() here — UntilDispatch.canProceed
            // invokes `afterAction` as a side effect when the condition holds (@21-29), so probing
            // it from a logger would fire real battle logic.
            // The tail of Cobblemon's own battle log holds the last line WRITTEN to Showdown and the
            // last message received from it. When Showdown dies, that last write is the input that
            // killed it — the one fact every earlier stall line was missing.
            val tail = battle.battleLog.asReversed().asSequence()
                .filter { it.isNotBlank() }
                .take(4)
                .map { it.replace('\n', ' ').take(160) }
                .toList()
                .asReversed()
                .joinToString(" || ")
            "turn=${battle.turn} dispatches=${battle.dispatches.size} " +
                "gate=${battle.dispatchResult?.let { it::class.java.simpleName } ?: "null"} " +
                "started=${battle.started} ended=${battle.ended} | $actors | log: $tail"
        } catch (e: Exception) {
            "<no legible: ${e.message}>"
        }
    }

    /**
     * A choice was ACCEPTED for this actor, so they are present and playing: reset the AFK streak.
     *
     * Called from BattleActorMixin at the point where `mustChoose` has already flipped to false,
     * which is the only signal in the codebase that proves the submission was accepted rather than
     * silently dropped. Note this cannot live inside [cancelTimer]: [startTimer] calls that as its
     * very first line, so it fires on arming too and would clear the streak every turn.
     *
     * The TOTAL and the silence accumulator are deliberately NOT reset — that is what catches the
     * player who burns one turn and plays the next to keep any streak counter at zero forever.
     */
    fun notePlayerActed(battleId: UUID, actorUuid: UUID) {
        afkStreak.remove("$battleId:$actorUuid")
    }

    /**
     * Record that [actor] let a turn expire and the server had to play it for them, and forfeit the
     * match if they have crossed the AFK thresholds for this format.
     */
    private fun noteTurnExpired(battleId: UUID, actor: BattleActor, timeoutSeconds: Int) {
        try {
            if (actor !is PlayerBattleActor) return
            val playerUuid = actor.getPlayerUUIDs().firstOrNull() ?: return
            val match = ServiceLocator.battleStateManager.getMatchByBattleId(battleId) ?: return
            val fmt = ServiceLocator.seasonManager?.currentPreset?.getFormat(match.format) ?: return

            val key = "$battleId:$playerUuid"
            val streak = afkStreak.merge(key, 1, Int::plus) ?: 1
            val total = afkTotal.merge(key, 1, Int::plus) ?: 1
            val silence = afkSilence.merge(key, timeoutSeconds, Int::plus) ?: timeoutSeconds

            val crossedCount = streak >= fmt.maxConsecutiveAfkTurns || total >= fmt.maxTotalAfkTurns
            val crossedSilence = silence >= fmt.afkMinSilenceSeconds

            if (!crossedCount || !crossedSilence) {
                // Warn before punishing, through vanilla chat rather than the battle GUI: a player
                // whose Cobblemon UI is broken must still see why they are about to lose.
                actor.entity?.sendMessage(
                    Text.literal(
                        "§c⚠ §fTurno agotado sin elegir §7($streak seguidos, $total en total). " +
                            "§cSeguir sin jugar te dara la derrota."
                    ),
                    false
                )
                return
            }

            logger.warn(
                "[AFK] $playerUuid pierde el match ${match.id} por inaccion: $streak turnos seguidos, " +
                    "$total en total, ${silence}s de silencio acumulado (umbrales: " +
                    "${fmt.maxConsecutiveAfkTurns}/${fmt.maxTotalAfkTurns}/${fmt.afkMinSilenceSeconds}s)."
            )

            val opponents = (actor.battle?.actors ?: emptyList<BattleActor>())
                .flatMap { it.getPlayerUUIDs().toList() }
                .filter { it != playerUuid }

            // Never forfeit into the void: with no resolvable opponent this would hand EndHandler a
            // loser and no winner, and an AFK player would eat a ranked loss with nobody credited.
            // Let the other nets (personal clock, match duration) take it instead.
            if (opponents.isEmpty()) {
                logger.warn("[AFK] $playerUuid cruzo los umbrales pero no resuelvo rival en battle $battleId — no se fuerza la derrota")
                return
            }

            clearAfk(battleId, playerUuid)

            // Declare it inside the simulator first so Cobblemon runs its own victory teardown.
            BattleTerminator.forceLoss(battleId, playerUuid)

            // FORFEIT on purpose, not TIMEOUT: EndHandler only counts a FORFEIT as a flee, and the
            // queue-ban escalation is exactly the deterrent this needs. Losing on your own clock
            // while actually playing stays a plain TIMEOUT and carries no flee.
            // 2.4.11 · Telemetry stores AFK: an automatic loss is not a voluntary forfeit (plan §4.3 signals).
            ServiceLocator.battleCoordinator.closeMatch(
                match.id,
                MatchResult(
                    winnerUuids = opponents,
                    loserUuids = listOf(playerUuid),
                    reason = EndReason.FORFEIT
                ),
                telemetryReason = com.gashi.cobbleranked.feature.telemetry.TelemetryEndReason.AFK
            )
        } catch (e: Exception) {
            logger.error("[AFK] fallo evaluando inaccion en battle $battleId: ${e.message}", e)
        }
    }

    private fun clearAfk(battleId: UUID, playerUuid: UUID) {
        val key = "$battleId:$playerUuid"
        afkStreak.remove(key)
        afkTotal.remove(key)
        afkSilence.remove(key)
    }

    private fun clearStall(battleId: UUID) {
        stallSignature.remove(battleId)
        stallFirstSeen.remove(battleId)
        stallNudges.remove(battleId)
    }

    private fun resolveTurnTimeout(
        match: com.gashi.cobbleranked.core.model.match.Match,
        forced: Boolean = false
    ): Int {
        val fmt = ServiceLocator.seasonManager?.currentPreset?.getFormat(match.format) ?: return 90
        val base = if (forced && fmt.forcedSwitchTimer > 0) fmt.forcedSwitchTimer else fmt.turnTimer
        return base.coerceAtLeast(1)
    }

    fun shutdown() {
        timerScope.cancel()
        activeTimers.clear()
        turnStartTimes.clear()
        sendingActionBar.clear()
        timerGeneration.clear()
        deadStateFirstSeen.clear()
        pendingTimeouts.clear()
        respondioElReloj.clear()
        lastRequests.clear()
        afkStreak.clear()
        afkTotal.clear()
        afkSilence.clear()
        orphanFirstSeen.clear()
        stallSignature.clear()
        stallFirstSeen.clear()
        stallNudges.clear()
    }

    private fun onTimeout(battleId: UUID, actor: BattleActor, generation: Long, timeoutSeconds: Int) {
        val server = ServiceLocator.server
        val pendingKey = "$battleId:${actor.uuid}"
        if (server == null) {
            // Still release the slot (if we still own it) so the watchdog can re-arm later.
            if (timerGeneration[battleId]?.get(actor.uuid) == generation) {
                activeTimers[battleId]?.remove(actor.uuid)
                turnStartTimes[battleId]?.remove(actor.uuid)
                sendingActionBar[battleId]?.remove(actor.uuid)
                timerGeneration[battleId]?.remove(actor.uuid)
            }
            return
        }
        // Claim the actor BEFORE enqueueing: from here until the closure runs, the maps look
        // exactly like a frozen turn, and the watchdog must not "rescue" a timeout that is already
        // on its way (doing so cancelled the auto-select — see [pendingTimeouts]).
        pendingTimeouts[pendingKey] = System.currentTimeMillis()
        server.execute {
            pendingTimeouts.remove(pendingKey)
            // Stale-closure guard: only the CURRENT generation may act. A coroutine cancelled after
            // its final delay() can still enqueue this closure; without the guard it would clean a
            // NEWER timer's map entries, double-fire the chess clock, or auto-select a fresh turn.
            if (timerGeneration[battleId]?.get(actor.uuid) != generation) return@execute

            // Out of total time already: that is a loss, not an auto-picked move (2.0.95).
            if (PlayerTimerService.claimTimeoutIfOut(battleId, actor.uuid)) {
                activeTimers[battleId]?.remove(actor.uuid)
                turnStartTimes[battleId]?.remove(actor.uuid)
                sendingActionBar[battleId]?.remove(actor.uuid)
                timerGeneration[battleId]?.remove(actor.uuid)
                return@execute
            }

            if (actor is PlayerBattleActor) {
                actor.entity?.sendMessage(LangService.getText("turn_timeout_message"), false)
            }
            // v2.0.90 · Si el reloj contesta por el actor, queda anotado: la eleccion que el
            // jugador mando un instante antes llegara DESPUES y Cobblemon la anadiria al mismo
            // request, que es lo que congela el combate. Ver [respondioElReloj].
            if (autoSelectMove(actor)) {
                respondioElReloj["$battleId:${actor.uuid}"] = System.currentTimeMillis()
            }
            noteTurnExpired(battleId, actor, timeoutSeconds)
            // Stop the player clock WITHOUT the increment: the server played this turn, the player did
            // not, and not playing must not refill the clock (2.0.95).
            if (PlayerTimerService.isActive(battleId)) {
                PlayerTimerService.onTurnEnd(battleId, actor.uuid, creditIncrement = false)
            }
            activeTimers[battleId]?.remove(actor.uuid)
            turnStartTimes[battleId]?.remove(actor.uuid)
            sendingActionBar[battleId]?.remove(actor.uuid)
            timerGeneration[battleId]?.remove(actor.uuid)
        }
    }

    /** @return true si el reloj llego a mandar la accion por defecto de este actor. */
    private fun autoSelectMove(actor: BattleActor): Boolean {
        // CRITICAL: never submit for an actor that is not currently choosing. `request` stays
        // non-null until the WHOLE side's responses are flushed (writeShowdownResponse) — it is NOT
        // nulled when this actor picks. Verified in Cobblemon 1.7.3 bytecode: setActionResponses has
        // no mustChoose guard and APPENDS to `responses`, so a stale/ghost timer firing after this
        // actor already chose would double-submit, corrupt the Showdown write and freeze the battle.
        if (!actor.mustChoose) return false
        val request = actor.request ?: return false
        // Force switch must always be responded to, even when wait is set (double KO scenario)
        if (request.wait && !request.forceSwitch.any { it }) return false

        // Move request: Showdown "default" for every slot (its autoChoose always finds a legal
        // move+target, unlike the old hand-built picks that Showdown could reject post-flush).
        // Switch request: an explicit "switch <Pokemon>" per forced slot. `default` on a switch
        // request crashes Cobblemon's Showdown fork and silently kills the battle — that was the
        // "take too long to switch after a K.O. and the ranked ends in a draw" bug. See
        // [SafeAutoChoice].
        if (!submitAutoChoice(actor, request)) {
            logger.error("Default auto-select failed for actor ${actor.uuid} — force-ending match to avoid a frozen battle")
            forceEndForStall(actor)
            return false
        }

        // Detect total knockout (double-KO where Cobblemon may not fire BATTLE_VICTORY).
        checkTotalKnockout(actor)
        return true
    }

    /**
     * Answer the pending request for [actor] through Cobblemon (so its own state stays coherent):
     * `default` for a move request, explicit switches for a switch request. Returns true when the
     * choice was accepted.
     */
    private fun submitAutoChoice(actor: BattleActor, request: ShowdownActionRequest): Boolean {
        return try {
            val responses = SafeAutoChoice.build(actor, request) ?: run {
                logger.warn("[TurnTimer] No valid auto-choice for actor ${actor.uuid} (forceSwitch=${request.forceSwitch})")
                return false
            }
            autoSubmitting.set(true)
            try {
                actor.setActionResponses(responses)
            } finally {
                autoSubmitting.set(false)
            }
            if (SafeAutoChoice.isForcedSwitch(request)) {
                logger.info(
                    "[TurnTimer] Forced switch timed out for ${actor.uuid} in battle ${actor.battle.battleId}: " +
                        "sent ${responses.joinToString { it.javaClass.simpleName }}"
                )
            }
            // setActionResponses returns silently (nothing taken) on request==null or an oversized
            // list; only a lowered mustChoose proves the answer was accepted.
            !actor.mustChoose
        } catch (e: Exception) {
            logger.warn("[TurnTimer] Auto-choice failed for actor ${actor.uuid}: ${e.message}")
            false
        }
    }

    /**
     * Absolute last resort so a battle can NEVER hang: the actor that could not produce a legal
     * action forfeits; the opponent(s) win.
     */
    /** [telemetryReason] = the real cause when no clock ran out (2.4.12); null = the turn clock did (TIMEOUT). */
    private fun forceEndForStall(actor: BattleActor, telemetryReason: com.gashi.cobbleranked.feature.telemetry.TelemetryEndReason? = null) {
        val battle = actor.battle ?: return
        val battleId = battle.battleId
        val matchId = ServiceLocator.battleStateManager.getAllMatches().firstOrNull { match ->
            val state = match.state
            state is com.gashi.cobbleranked.core.model.match.MatchState.InProgress && state.battleId == battleId
        }?.id ?: return
        val stalledUuid = actor.getPlayerUUIDs().firstOrNull()
        val winners = battle.actors.flatMap { it.getPlayerUUIDs() }.filter { it != stalledUuid }
        ServiceLocator.battleCoordinator.closeMatch(
            matchId,
            MatchResult(
                winnerUuids = winners,
                loserUuids = if (stalledUuid != null) listOf(stalledUuid) else emptyList(),
                reason = EndReason.TIMEOUT
            ),
            telemetryReason = telemetryReason
        )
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

        ServiceLocator.battleCoordinator.closeMatch(
            matchId,
            MatchResult(
                winnerUuids = emptyList(),
                loserUuids = emptyList(),
                reason = EndReason.TIMEOUT
            ),
            // 2.4.4 · Both teams at zero is a real draw (telemetry outcome DRAW, not «no result»).
            draw = true,
            // 2.4.12 · No clock ran out: telemetry stores KNOCKOUT (the game keeps TIMEOUT).
            telemetryReason = com.gashi.cobbleranked.feature.telemetry.TelemetryEndReason.KNOCKOUT
        )
    }
}
