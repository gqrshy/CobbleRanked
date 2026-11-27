package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.api.event.CobbleRankedEvents
import com.gashi.cobbleranked.core.model.match.*
import com.gashi.cobbleranked.core.service.MatchPair
import com.gashi.cobbleranked.feature.arena.ArenaManager
import com.gashi.cobbleranked.feature.arena.PositionService
import com.gashi.cobbleranked.feature.battle.handler.*
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.feature.restriction.RestrictionLevel
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.crossserver.CrossServerManager
import com.gashi.cobbleranked.integration.crossserver.VelocityTransfer
import com.gashi.cobbleranked.presentation.notification.AdminNotification
import com.gashi.cobbleranked.util.AsyncExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket
import net.minecraft.network.packet.s2c.play.TitleS2CPacket
import net.minecraft.registry.RegistryKey
import net.minecraft.registry.RegistryKeys
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.math.Box
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import com.cobblemon.mod.common.pokemon.Pokemon

class BattleCoordinator(
    private val arenaManager: ArenaManager,
    private val stateManager: BattleStateManager,
    private val prepareHandler: PrepareHandler,
    private val teamSelectionHandler: TeamSelectionHandler,
    private val leadSelectionHandler: LeadSelectionHandler,
    private val startHandler: StartHandler,
    private val endHandler: EndHandler,
    private val scope: CoroutineScope
) {
    // Store teams by match ID for mission recording
    private val matchTeams = ConcurrentHashMap<UUID, Map<UUID, List<Pokemon>>>()

    // Track matches being ended to prevent duplicate processing (race condition guard)
    /** 2.4.16 · One close per match plus the «left during selection» mark (telemetry DISCONNECT, not CANCEL). */
    private val closes = CloseAdmission()

    /**
     * Called on disconnect BEFORE the selection GUIs are cleared: the selector may then fail and cancelMatch win the
     * close before the server-thread DISCONNECT close runs. Telemetry only; the game result does not change.
     */
    fun noteDisconnect(playerUuid: UUID) {
        if (com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.capturingGen() == null) return
        runCatching {
            stateManager.getMatchByPlayer(playerUuid)?.let { m ->
                // Re-read under the admission lock: no mark once a close was admitted or the match is gone.
                closes.noteLeft(m.id) {
                    val s = stateManager.getMatch(m.id)?.state
                    s is MatchState.TeamSelection || s is MatchState.LeadSelection
                }
            }
        }
    }

    // Battle created for each match, independent of the match state (which endMatch replaces with
    // Ended): the source endMatch uses to tear the battle down.
    private val matchBattles = ConcurrentHashMap<UUID, UUID>()
    /** 2.4.4 · When each tracked battle was created (telemetry started_at; the match's own startedAt is the matching time). */
    private val battleStartTimes = ConcurrentHashMap<UUID, Long>()

    // Cooldown for arena availability notifications (5 minutes)
    private val NOTIFICATION_COOLDOWN = 300000L
    private var lastNoArenaNotification = 0L

    // Accurate reason for the last teleport/countdown failure, so cancelMatch stops blaming a
    // "disconnect" when the real cause is a missing arena world or a failed teleport.
    private var lastArenaFailReason: String? = null
    fun startMatch(pair: MatchPair): Match? {
        val arena = arenaManager.acquireArena() ?: run {
            val now = System.currentTimeMillis()
            if (now - lastNoArenaNotification > NOTIFICATION_COOLDOWN) {
                AdminNotification.notifyNoArenas()
                lastNoArenaNotification = now
                CobbleRankedMod.logger.warn("[BattleCoordinator] No arenas available for match: ${pair.player1.uuid} vs ${pair.player2.uuid}")
            }
            return null
        }

        val match = Match(
            id = UUID.randomUUID(),
            format = pair.player1.format,
            type = if (pair.player1.isRanked) MatchType.RANKED else MatchType.CASUAL,
            arena = arena,
            players = listOf(
                MatchPlayer(pair.player1.uuid, team = 0, elo = pair.player1.elo),
                MatchPlayer(pair.player2.uuid, team = 1, elo = pair.player2.elo)
            ),
            state = MatchState.Preparing,
            startedAt = Instant.now(),
            seasonName = ServiceLocator.seasonManager?.currentSeason?.name
        )

        stateManager.register(match)

        // Fire MATCH_FOUND event for external integrations
        // A throwing external listener must not abort us between register() and the lifecycle
        // launch: that left a zombie match holding the arena and both players at ARENA level.
        try {
            CobbleRankedEvents.MATCH_FOUND.invoker().onMatchFound(match)
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[BattleCoordinator] MATCH_FOUND listener failed for match ${match.id}: ${e.message}", e)
        }

        // NOTE (audit A1/A3): `recordBattle` is now called from EndHandler when the match
        // actually completes — recording at startMatch caused two-player queues to stall for
        // up to `relaxAfterSeconds` after a cancelled ready check.

        match.players.forEach { player ->
            RestrictionService.setLevel(player.uuid, RestrictionLevel.ARENA)
        }

        scope.launch {
            try {
                val timeoutMinutes = ServiceLocator.config.battle.competitive.pendingMatchTimeoutMinutes
                val completed = withTimeoutOrNull(timeoutMinutes.toLong() * 60_000L) {
                    runMatchLifecycle(match)
                }
                if (completed == null) {
                    CobbleRankedMod.logger.warn("[BattleCoordinator] Match ${match.id} timed out after $timeoutMinutes minutes (pending match timeout)")
                    cancelMatch(match, "Match timed out")
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("Exception in match lifecycle: ${e.message}", e)
                cancelMatch(match, "Internal error occurred")
            }
        }

        return match
    }

    /**
     * Start match directly without ReadyGUI (for cross-server mode).
     * Players already confirmed ready on lobby server, skip to arena teleport.
     */
    fun startMatchDirectly(pair: MatchPair): Match? {
        val arena = arenaManager.acquireArena() ?: run {
            val now = System.currentTimeMillis()
            if (now - lastNoArenaNotification > NOTIFICATION_COOLDOWN) {
                AdminNotification.notifyNoArenas()
                lastNoArenaNotification = now
                CobbleRankedMod.logger.warn("[BattleCoordinator] No arenas available for direct match: ${pair.player1.uuid} vs ${pair.player2.uuid}")
            }
            return null
        }

        // Sync available arena count to Redis for cross-server awareness
        val crossServerManager = ServiceLocator.crossServerManager
        if (crossServerManager != null && crossServerManager.isBattleServer()) {
            crossServerManager.getRedisManager()?.set(
                "available_arenas",
                arenaManager.getStatistics().available.toString(),
                5
            )
        }

        val match = Match(
            id = UUID.randomUUID(),
            format = pair.player1.format,
            type = if (pair.player1.isRanked) MatchType.RANKED else MatchType.CASUAL,
            arena = arena,
            players = listOf(
                MatchPlayer(pair.player1.uuid, team = 0, elo = pair.player1.elo),
                MatchPlayer(pair.player2.uuid, team = 1, elo = pair.player2.elo)
            ),
            state = MatchState.Preparing,
            startedAt = Instant.now(),
            seasonName = ServiceLocator.seasonManager?.currentSeason?.name
        )

        stateManager.register(match)

        // Fire MATCH_FOUND event for external integrations
        // A throwing external listener must not abort us between register() and the lifecycle
        // launch: that left a zombie match holding the arena and both players at ARENA level.
        try {
            CobbleRankedEvents.MATCH_FOUND.invoker().onMatchFound(match)
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[BattleCoordinator] MATCH_FOUND listener failed for match ${match.id}: ${e.message}", e)
        }

        // NOTE (audit A1/A3): `recordBattle` is now called from EndHandler when the match
        // actually completes — recording at startMatch caused two-player queues to stall for
        // up to `relaxAfterSeconds` after a cancelled ready check.

        scope.launch {
            try {
                val timeoutMinutes = ServiceLocator.config.battle.competitive.pendingMatchTimeoutMinutes
                val completed = withTimeoutOrNull(timeoutMinutes.toLong() * 60_000L) {
                    runMatchLifecycleDirectly(match)
                }
                if (completed == null) {
                    CobbleRankedMod.logger.warn("[BattleCoordinator] Direct match ${match.id} timed out after $timeoutMinutes minutes (pending match timeout)")
                    cancelMatch(match, "Match timed out")
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("Exception in direct match lifecycle: ${e.message}", e)
                cancelMatch(match, "Internal error occurred")
            }
        }

        return match
    }

    /**
     * Match lifecycle for cross-server mode - skips ReadyGUI preparation.
     */
    private suspend fun runMatchLifecycleDirectly(match: Match) {
        val timing = ServiceLocator.config.main.crossServer.timing

        // Delay before starting (matchFoundDelaySeconds) to allow players to arrive
        delay(timing.matchFoundDelaySeconds.toLong() * 1000)

        // Save positions and apply ARENA restriction immediately (already confirmed ready on lobby)
        match.players.forEach { matchPlayer ->
            ServiceLocator.server?.playerManager?.getPlayer(matchPlayer.uuid)?.let { serverPlayer ->
                PositionService.save(serverPlayer)
            }
            RestrictionService.setLevel(matchPlayer.uuid, RestrictionLevel.ARENA)
        }

        // Teleport players to arena and run 5-second countdown
        // Use playerArrivalTimeoutSeconds as max wait for cross-server player arrival
        val teleportSuccess = withTimeoutOrNull(timing.playerArrivalTimeoutSeconds.toLong() * 1000) {
            teleportAndCountdown(match)
        } ?: false
        if (!teleportSuccess) {
            cancelMatch(match, lastArenaFailReason ?: "players did not arrive in the arena in time")
            return
        }

        // 2.4.51 · «Salir» pressed during the arena countdown: cancel before the team step
        if (AbandonoSala.abandonada(match.id)) {
            cancelMatch(match, "Left during the countdown")
            return
        }
        if (!isStillRegistered(match)) return
        stateManager.updateState(match.id, MatchState.TeamSelection)
        val teams = teamSelectionHandler.handle(match)
        if (teams == null || AbandonoSala.abandonada(match.id)) {
            cancelMatch(match, "Team selection failed")
            return
        }

        // Lead selection phase
        if (!isStillRegistered(match)) return
        stateManager.updateState(match.id, MatchState.LeadSelection)
        val leadOrderedTeams = leadSelectionHandler.handle(match, teams)
        if (leadOrderedTeams == null || AbandonoSala.abandonada(match.id)) {
            cancelMatch(match, "Lead selection failed")
            return
        }

        // Store teams for mission recording
        matchTeams[match.id] = leadOrderedTeams

        if (!isStillRegistered(match)) return
        stateManager.updateState(match.id, MatchState.Starting)

        // Delay before battle start for cross-server mode
        delay(timing.battleStartDelaySeconds.toLong() * 1000)

        if (!isStillRegistered(match)) return
        val battleId = startHandler.handle(match, leadOrderedTeams, trackBattle(match))
        if (battleId == null) {
            cancelMatch(match, "Failed to start battle")
            return
        }
    }

    private suspend fun runMatchLifecycle(match: Match) {
        val prepared = prepareHandler.handle(match)
        if (!prepared || AbandonoSala.abandonada(match.id)) {
            cancelMatch(match, "A player disconnected during preparation")
            return
        }
        // 2.4.51 · From here to the team step (teleport + arena countdown) «Salir» still applies
        AbandonoSala.preparada(match.id)

        // Both players confirmed Ready - now save positions and apply ARENA restriction
        match.players.forEach { matchPlayer ->
            ServiceLocator.server?.playerManager?.getPlayer(matchPlayer.uuid)?.let { serverPlayer ->
                PositionService.save(serverPlayer)
            }
            RestrictionService.setLevel(matchPlayer.uuid, RestrictionLevel.ARENA)
        }

        // Teleport players to arena and run 5-second countdown
        val teleportSuccess = teleportAndCountdown(match)
        if (!teleportSuccess) {
            cancelMatch(match, lastArenaFailReason ?: "could not start the match in the arena")
            return
        }

        // 2.4.51 · «Salir» pressed during the arena countdown: cancel before the team step
        if (AbandonoSala.abandonada(match.id)) {
            cancelMatch(match, "Left during the countdown")
            return
        }
        if (!isStillRegistered(match)) return
        stateManager.updateState(match.id, MatchState.TeamSelection)
        val teams = teamSelectionHandler.handle(match)
        if (teams == null || AbandonoSala.abandonada(match.id)) {
            cancelMatch(match, "Team selection failed")
            return
        }

        // Lead selection phase - players choose which Pokemon to send out first
        if (!isStillRegistered(match)) return
        stateManager.updateState(match.id, MatchState.LeadSelection)
        val leadOrderedTeams = leadSelectionHandler.handle(match, teams)
        if (leadOrderedTeams == null || AbandonoSala.abandonada(match.id)) {
            cancelMatch(match, "Lead selection failed")
            return
        }

        // Store teams for mission recording when match ends
        matchTeams[match.id] = leadOrderedTeams

        if (!isStillRegistered(match)) return
        stateManager.updateState(match.id, MatchState.Starting)
        if (!isStillRegistered(match)) return
        val battleId = startHandler.handle(match, leadOrderedTeams, trackBattle(match))
        if (battleId == null) {
            cancelMatch(match, "Failed to start battle")
            return
        }
    }

    /**
     * [battleFacts] = telemetry reader of a battle the caller still holds (Cobblemon end events, server thread):
     * run only after the idempotency guard below admitted this close.
     */
    /**
     * The 2.3.35 entry point, kept with its exact JVM signature (void endMatch(UUID, MatchResult)) for integrations
     * compiled against older versions. Same close as [closeMatch].
     */
    fun endMatch(matchId: UUID, result: MatchResult) {
        closeMatch(matchId, result)
    }

    /**
     * 2.4.6 · The close itself. [draw] = the close decided a real draw (match clock tied, total knockout; telemetry
     * only, kept out of MatchResult). Returns true when this call admitted the close (false = already closing or gone).
     * 2.4.11 · [telemetryReason] = end_reason stored by telemetry when the game's reason is not the real cause
     * (Cobblemon's own forfeit arrives as a victory = BATTLE_END; the AFK loss is FORFEIT for the queue penalty).
     * 2.4.12 · Typed, and passed by every branch whose game reason hides the cause (see TelemetryEndReason).
     * Telemetry only: the game keeps [result] as is.
     */
    fun closeMatch(
        matchId: UUID,
        result: MatchResult,
        draw: Boolean = false,
        telemetryReason: com.gashi.cobbleranked.feature.telemetry.TelemetryEndReason? = null,
        battleFacts: (() -> com.gashi.cobbleranked.feature.telemetry.MatchCapture.BattleFacts?)? = null
    ): Boolean {
        // Idempotency guard: prevent duplicate endMatch processing (race condition). 2.4.16 · Admission also takes
        // the disconnect mark (this close is told its reason by its caller).
        com.gashi.cobbleranked.feature.battle.MatchAbsence.take(matchId)
        if (closes.admit(matchId) == null) {
            CobbleRankedMod.logger.debug("endMatch already in progress for match $matchId, skipping duplicate call")
            return false
        }

        val match = stateManager.getMatch(matchId)
        if (match == null) {
            closes.release(matchId)
            return false
        }

        val currentState = match.state
        // OBSERVABILITY: match STARTS are logged by BattleAdapter, ends were not logged at all. That
        // asymmetry made a real incident indistinguishable from a match that simply closed normally
        // — during the Kalos stall on 2026-08-05 there was no way to tell whether any safety net had
        // fired, because a successful close and a match that never closed look identical in the log.
        // tipo/formato matter as much as the reason: a CASUAL match never enters EndHandler's ELO
        // block at all, so "I won and got +0" is expected behaviour there. Without the type in this
        // line there is no way to tell that apart from a real rating bug — which is exactly the dead
        // end hit while investigating a +0 report on 2026-09-03.
        CobbleRankedMod.logger.info(
            "[BattleCoordinator] Ending match $matchId — tipo=${match.type} formato=${match.format} " +
                "reason=${result.reason} winners=${result.winnerUuids} losers=${result.loserUuids} " +
                "state=${currentState::class.simpleName}"
        )
        val teams = matchTeams[matchId] ?: emptyMap()
        // Season the battle closed in, pinned now (before any DB wait) for the win-trade booking.
        val seasonAtClose = ServiceLocator.seasonManager?.currentSeason?.name
        // Stop every clock NOW, not after EndHandler's 5+ seconds of delays: until then the battle
        // may still be live, and a turn timer, the chess clock or the match clock firing into a
        // match that already has its result only produces noise (auto-selected moves, a second
        // TIMEOUT attempt). The battle itself is torn down in `finally`, after the result is
        // applied, so Cobblemon's own victory chain (>forcelose -> |win|) still gets to play.
        if (currentState is MatchState.InProgress) {
            TurnTimerService.cleanupBattle(currentState.battleId)
            BattleTimerService.cleanupBattle(currentState.battleId)
        }

        // 2.4.0 · Anti win-trade v2 telemetry: one immutable snapshot, taken here (clocks stopped, nothing
        // torn down yet). Each field is read in its own runCatching; this can only yield null, never throw.
        // 2.4.2 · A close off the server thread asks for the battle facts NOW (next server task), not after
        // the verdict and EndHandler. The row is queued in `finally`, once the v1 verdict and ELO are noted.
        val telemetry = try {
            com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.admit(
                com.gashi.cobbleranked.feature.telemetry.MatchCapture.capture(
                    match, result, (currentState as? MatchState.InProgress)?.battleId ?: matchBattles[matchId],
                    battleStartTimes[matchId], battleFacts, draw, telemetryReason
                )
            )?.also { com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.prefetch(it) }
        } catch (_: Throwable) { null }

        scope.launch {
            try {
                // Anti win-trading verdict first, outside the 30 s budget that applies the result
                // and pays rewards. No outer timeout: WinTradeGuard.evaluate bounds itself (~17 s
                // worst case) and always returns the verdict that matches what was stored, so it is
                // never overridden here by a payout while a void may be stored or committing.
                val winTrade = try {
                    endHandler.evaluateWinTrade(
                        match, result,
                        battleCreated = currentState is MatchState.InProgress,
                        seasonAtClose = seasonAtClose
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[BattleCoordinator] win-trade evaluation failed for match ${match.id}: ${e.message}; paid")
                    com.gashi.cobbleranked.feature.battle.WinTradeGuard.Verdict.ALLOW
                }
                if (com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.capturingGen() != null) try {
                    // 2.4.3 · The season v1 was actually asked to book: from the same decision evaluateWinTrade
                    // takes (null when it allowed without a booking, e.g. a draw, or booked seasonless).
                    val seasonV1 = endHandler.winTradeSeason(
                        match, result, battleCreated = currentState is MatchState.InProgress, seasonAtClose = seasonAtClose
                    )
                    com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.noteV1(
                        match.id.toString(), seasonV1, winTrade.voided, winTrade.reason.name
                    )
                } catch (_: Throwable) {}

                // Timeout prevents hanging indefinitely if endHandler blocks (30s should be enough)
                val handlerCompleted = withTimeoutOrNull(30_000L) {
                    endHandler.handle(match, result, teams, winTrade)
                    true
                } ?: false

                if (!handlerCompleted) {
                    CobbleRankedMod.logger.error("[BattleCoordinator] endHandler.handle() timed out for match ${match.id}")
                }

                // 2.4.10 · ONE public result for the match state and MATCH_ENDED, as in 2.3.35 (both handed the same
                // object). A public endMatch keeps the integration's own result untouched; the victory/flee closes
                // (battleFacts != null) carry telemetry's unmodifiable protocol copy, so they publish a mutable copy
                // of their own, made here off the server thread; telemetry keeps its copy apart.
                val publicResult = if (battleFacts != null) result.copy(battleLog = ArrayList(result.battleLog)) else result
                stateManager.updateState(matchId, MatchState.Ended(publicResult))

                // Fire MATCH_ENDED event for external integrations
                CobbleRankedEvents.MATCH_ENDED.invoker().onMatchEnded(match, publicResult)

                // Sync available arena count to Redis after match ends
                val crossServerManager = ServiceLocator.crossServerManager
                if (crossServerManager != null && crossServerManager.isBattleServer()) {
                    crossServerManager.getRedisManager()?.set(
                        "available_arenas",
                        arenaManager.getStatistics().available.toString(),
                        5
                    )
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("Exception in endMatch: ${e.message}", e)
            } finally {
                // 2.4.0 · O(1) hand-off (2.4.2: battle facts were read at the close, see prefetch above).
                try { com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.submit(telemetry) } catch (_: Throwable) {}
                // The state captured at the start can be stale: a disconnect handled while the
                // match was still Starting may have been followed by the battle being created.
                val finalState = stateManager.getMatch(matchId)?.state
                val trackedBattle = matchBattles.remove(matchId)
                battleStartTimes.remove(matchId)
                com.gashi.cobbleranked.feature.telemetry.MatchCapture.retire(trackedBattle)
                val battleToClean = trackedBattle ?: (finalState as? MatchState.InProgress)?.battleId
                    ?: (currentState as? MatchState.InProgress)?.battleId

                // Always clean up resources even if handler fails
                stateManager.unregister(matchId)
                AbandonoSala.olvida(matchId)
                arenaManager.setInUse(match.arena.name, false)
                matchTeams.remove(matchId)
                closes.release(matchId)

                // Clear restrictions for all players
                match.players.forEach { player ->
                    RestrictionService.clear(player.uuid)
                }

                // If EndHandler threw or timed out before teleporting players out (it clears the
                // saved position once it has), they would be left standing in the arena. Same-server
                // mode only: on a cross-server battle server the transfer takes them home.
                val crossServerBattle = ServiceLocator.crossServerManager?.let { it.isEnabled && it.isBattleServer() } == true
                if (!crossServerBattle) {
                    match.players.forEach { player ->
                        if (PositionService.get(player.uuid) != null) {
                            // Offline players keep their saved position: PlayerConnectionListener
                            // restores it when they log back in (they were saved inside the arena).
                            val online = ServiceLocator.server?.playerManager?.getPlayer(player.uuid)
                            if (online != null) {
                                CobbleRankedMod.logger.warn("[BattleCoordinator] Match $matchId closed without returning ${online.name.string}; restoring position")
                                PositionService.restore(online, clearOnSuccess = true)
                            }
                        }
                    }
                }

                // Clean up turn timers, battle timer, and battle entities
                if (battleToClean != null) {
                    TurnTimerService.cleanupBattle(battleToClean)
                    BattleTimerService.cleanupBattle(battleToClean)
                    cleanupBattleEntities(battleToClean, match)
                }

                // Global queue: a player who travelled from another region for this match goes home.
                ServiceLocator.globalQueue?.onMatchClosed(match)
            }
        }
        return true
    }

    /**
     * Cleanup battle entities after match ends.
     * For timeout/abnormal endings: force-stops the battle.
     * For natural victories: battle already ended by Cobblemon (recalled with animation).
     * Entity cleanup is delayed 5s to allow Cobblemon's return-to-ball animation to play.
     */
    private fun cleanupBattleEntities(battleId: UUID, match: Match) {
        // THREADING: endMatch's coroutine runs on Dispatchers.Default, but ending a Cobblemon battle
        // (Graal write, packets, closeBattle) and touching world entities must happen on the server
        // thread — BattleTerminator documents it, and an off-thread entity.discard() can corrupt the
        // world's entity list mid-tick. Both steps are therefore posted to the server thread.
        AsyncExecutor.runOnMainThread {
            try {
                val battle = BattleRegistry.getBattle(battleId)
                if (battle != null) {
                    CobbleRankedMod.logger.info("[BattleCoordinator] Force-stopping battle $battleId")
                    // NOT battle.stop(): that writes ">forcetie" first, and Showdown's |tie| has no
                    // parser in ShowdownInterpreter (only faint/turn/win), so it is dead weight at best
                    // and a Graal TypeError at worst when the stream is already closed. end() is the
                    // half that actually cleans up. A decisive result must be declared with
                    // BattleTerminator.forceLoss BEFORE reaching this point.
                    BattleTerminator.endWithoutResult(battle)
                } else {
                    CobbleRankedMod.logger.debug("[BattleCoordinator] Battle $battleId already ended naturally")
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[BattleCoordinator] Failed to stop battle: ${e.message}", e)
            }
        }

        // Delayed entity cleanup: allow Cobblemon's recall animation to play (5 seconds)
        // Cobblemon's postBattleEntityOperation handles the return-to-ball animation
        scope.launch {
            delay(5000)
            AsyncExecutor.runOnMainThread {
                cleanupRemainingEntities(match, battleId)
                // ANTI-DUPE: release the clone registry only AFTER the lingering entities are gone —
                // interaction with them stays blocked for the entire recall/cleanup window.
                BattleCloneRegistry.clearBattle(battleId)
            }
        }
    }

    /**
     * Clean up any Pokemon entities still remaining after battle end.
     * Safety net for entities that weren't recalled by Cobblemon's animation.
     */
    private fun cleanupRemainingEntities(match: Match, battleId: UUID) {
        try {
            val server = ServiceLocator.server ?: return

            // Search around arena area (players may have been teleported away)
            val arenaWorldKey = RegistryKey.of(RegistryKeys.WORLD, match.arena.world)
            val arenaWorld = server.getWorld(arenaWorldKey) ?: return

            // Use center between both player positions for search
            val centerX = (match.arena.player1Pos.x + match.arena.player2Pos.x) / 2
            val centerZ = (match.arena.player1Pos.z + match.arena.player2Pos.z) / 2
            val searchRadiusBlocks = 64

            val searchBox = Box(
                centerX - searchRadiusBlocks,
                arenaWorld.bottomY.toDouble(),
                centerZ - searchRadiusBlocks,
                centerX + searchRadiusBlocks,
                arenaWorld.topY.toDouble(),
                centerZ + searchRadiusBlocks
            )

            val playerUuids = match.players.map { it.uuid }.toSet()
            val pokemonEntities = arenaWorld.getEntitiesByClass(
                PokemonEntity::class.java,
                searchBox
            ) { entity ->
                // 2.4.37 · only this battle's clone objects: a Pokémon a player sends out near the arena meanwhile is
                // his own (same UUID as its clone) and stays
                entity.owner?.uuid in playerUuids && BattleCloneRegistry.isCloneOf(battleId, entity.pokemon)
            }

            if (pokemonEntities.isNotEmpty()) {
                CobbleRankedMod.logger.info("[BattleCoordinator] Cleaning up ${pokemonEntities.size} remaining Pokemon entities in arena ${match.arena.name}")
                for (entity in pokemonEntities) {
                    entity.discard()
                }
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[BattleCoordinator] Failed to cleanup remaining Pokemon entities: ${e.message}")
        }
    }

    /**
     * The match lifecycle coroutine is not cancelled when the match is closed from outside (admin
     * forceend, a disconnect handled by endMatch, the reaper). Every phase re-checks this, so a
     * closed match never goes on to teleport, open GUIs or start an untracked Cobblemon battle.
     */
    private fun isStillRegistered(match: Match): Boolean {
        val registered = stateManager.getMatch(match.id) != null
        if (!registered) {
            CobbleRankedMod.logger.info("[BattleCoordinator] Match ${match.id} was closed during its lifecycle; stopping it here")
        }
        return registered
    }

    /** Registers the battle on the server thread in the tick it is created (see StartHandler). */
    private fun trackBattle(match: Match): (UUID) -> Boolean = { battleId ->
        // Also refuse while endMatch is applying a result: its finally would otherwise never
        // learn about this battle (the state is replaced by Ended) and leave it running.
        if (stateManager.getMatch(match.id) == null || closes.isEnding(match.id)) {
            false
        } else {
            // 2.4.5 · Time first, then the id: a close that sees the id (ConcurrentHashMap happens-before) sees the time.
            if (com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.capturingGen() != null) {
                battleStartTimes[match.id] = System.currentTimeMillis()
            }
            matchBattles[match.id] = battleId
            // 2.4.9 · Telemetry keeps the battle object itself: Cobblemon may remove it from its registry
            // (disconnect handler, battle gone) before a close reads it.
            com.gashi.cobbleranked.feature.telemetry.MatchCapture.hold(battleId)
            stateManager.updateState(match.id, MatchState.InProgress(battleId))
            true
        }
    }

    /**
     * 2.4.18 · Telemetry DISCONNECT when a player left during selection (the mark) or a pre-battle step gave up
     * because a player was gone ([MatchAbsence], taken first so it never outlives the match).
     */
    private fun cancelMatch(match: Match, reasonIn: String) {
        // 2.4.50 · Left from the room with «Salir»: both players are told who left.
        val reason = AbandonoSala.motivo(match) ?: reasonIn
        val disconnected = com.gashi.cobbleranked.feature.battle.MatchAbsence.take(match.id)
        // Already closed by endMatch (disconnect, forceend, reaper): its own cleanup ran, and a
        // second pass would restore positions twice and message the winner "match cancelled".
        if (stateManager.getMatch(match.id) == null) {
            CobbleRankedMod.logger.debug("cancelMatch: match ${match.id} is no longer registered, skipping")
            AbandonoSala.olvida(match.id)
            return
        }
        // Guard: if match is already being ended via endMatch (e.g., disconnect forfeit), skip.
        // 2.4.16 · The same step takes the «left during selection» mark.
        val leftWhileChoosing = closes.admit(match.id)
        if (leftWhileChoosing == null) {
            CobbleRankedMod.logger.debug("cancelMatch: match ${match.id} is already ending, skipping")
            return
        }
        // 2.4.0 · telemetry: a close without a result (end_reason CANCEL). O(1), never throws.
        // 2.4.4 · A battle may already exist (the pending-match timeout can fire during the start music, after
        // the battle was created and tracked): then had_battle = 1 and its facts are read like any other close.
        val createdBattle = matchBattles[match.id] ?: (stateManager.getMatch(match.id)?.state as? MatchState.InProgress)?.battleId
        try {
            // 2.4.5 · Stop its clocks before the capture, as endMatch does: nothing they fire after the cancel
            // decision can reach the row (they would only hit an unregistered match anyway).
            if (createdBattle != null) {
                TurnTimerService.cleanupBattle(createdBattle)
                BattleTimerService.cleanupBattle(createdBattle)
            }
            val snap = com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.admit(
                com.gashi.cobbleranked.feature.telemetry.MatchCapture.captureCancel(match, createdBattle, battleStartTimes[match.id],
                    reason = if (leftWhileChoosing || disconnected) "DISCONNECT" else "CANCEL")
            )
            com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.prefetch(snap)
            com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.submit(snap)
        } catch (_: Throwable) {}

        try {
            val cancelMessage = LangService.getText("match_cancelled_message", "{reason}" to reason)
            val crossServer = ServiceLocator.crossServerManager

            // Cross-server battle server: transfer players back to origin
            if (crossServer?.isEnabled == true && crossServer.isBattleServer()) {
                match.players.forEach { player ->
                    ServiceLocator.server?.playerManager?.getPlayer(player.uuid)?.let { serverPlayer ->
                        serverPlayer.sendMessage(cancelMessage)
                        MusicService.stopAll(serverPlayer)
                        val originServer = crossServer.getPlayerOriginServer(player.uuid)
                        if (!originServer.isNullOrBlank()) {
                            CobbleRankedMod.logger.info("[cancelMatch] Sending ${serverPlayer.name.string} back to origin server: $originServer")
                            VelocityTransfer.transferPlayer(serverPlayer, originServer)
                        } else {
                            CobbleRankedMod.logger.warn("[cancelMatch] No origin server found for ${serverPlayer.name.string}, using PositionService.restore()")
                            PositionService.restore(serverPlayer)
                        }
                    }
                    RestrictionService.clear(player.uuid)
                    PositionService.clear(player.uuid)
                }
                // Clean up match_ready keys from Redis
                match.players.forEach { player ->
                    crossServer.getRedisManager()?.del("match_ready:${player.uuid}")
                }
            } else {
                // Same-server or lobby: normal cancel flow
                match.players.forEach { player ->
                    val serverPlayer = ServiceLocator.server?.playerManager?.getPlayer(player.uuid)
                    if (serverPlayer != null) {
                        serverPlayer.sendMessage(cancelMessage)
                        MusicService.stopAll(serverPlayer)
                        PositionService.restore(serverPlayer)
                        PositionService.clear(player.uuid)
                    }
                    // 2.4.52 · An offline player keeps the saved position, as in closeMatch: they were saved
                    // inside the arena (e.g. «Salir» or a disconnect during the countdown), and
                    // PlayerConnectionListener sends them back there when they log in.
                    RestrictionService.clear(player.uuid)
                }
            }

            // Clean up match_ready keys for non-battle-server cross-server mode
            if (crossServer?.isEnabled == true && !crossServer.isBattleServer()) {
                match.players.forEach { player ->
                    crossServer.getRedisManager()?.del("match_ready:${player.uuid}")
                }
            }

            stateManager.updateState(match.id, MatchState.Cancelled)
            stateManager.unregister(match.id)
            arenaManager.setInUse(match.arena.name, false)

            // Sync arena availability to Redis
            if (crossServer?.isBattleServer() == true) {
                crossServer.getRedisManager()?.set("available_arenas", arenaManager.getStatistics().available.toString(), 5)
            }

            matchTeams.remove(match.id)
            matchBattles.remove(match.id).also { battleStartTimes.remove(match.id) }
                .also { com.gashi.cobbleranked.feature.telemetry.MatchCapture.retire(it) }

            // 2.4.35 · A battle that already exists (the pending-match timeout can fire during the start music,
            // after the battle was created) is ended without a result, as endMatch does, instead of being left
            // running with no ranked match behind it. The match is unregistered first, so the battle-end
            // listeners find no match and claim nothing; the clone registry is released after the recall.
            if (createdBattle != null) {
                try {
                    CobbleRankedMod.logger.info("[cancelMatch] Ending battle $createdBattle of cancelled match ${match.id}")
                    cleanupBattleEntities(createdBattle, match)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.warn("[cancelMatch] Failed to end battle $createdBattle: ${e.message}")
                }
            }

            // CRITICAL FIX (audit A4): also remove players from the queue list so they aren't
            // "ghost-queued" forever after a cancelled/timed-out match. Without this, the only
            // way out is for the player to manually rejoin queue.
            match.players.forEach { player ->
                try {
                    ServiceLocator.queueManager.removeFromQueue(player.uuid, clearRestriction = true)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.warn("[cancelMatch] Failed to remove ${player.uuid} from queue: ${e.message}")
                }
            }

            // CRITICAL FIX (audit A1+A3): forget the recent-opponent record so the same two
            // players can be re-paired immediately. Otherwise their pair stays in the recent
            // tracker for `expirationSeconds` (default 300s) and the queue stalls.
            if (match.players.size >= 2) {
                try {
                    ServiceLocator.recentOpponentTracker.clearPair(match.players[0].uuid, match.players[1].uuid)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.warn("[cancelMatch] Failed to clear recent-opponent pair: ${e.message}")
                }
            }
        } finally {
            closes.release(match.id)
            // Global queue: a player who travelled from another region for this match goes home.
            ServiceLocator.globalQueue?.onMatchClosed(match)
            // 2.4.50 · «Salir» from the room: the leaver's flee penalty and the rival back in the queue.
            try { AbandonoSala.cerrada(match) } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[cancelMatch] AbandonoSala failed for ${match.id}: ${e.message}", e)
            }
        }
    }

    fun getMatch(matchId: UUID): Match? = stateManager.getMatch(matchId)

    fun getMatchByPlayer(playerUuid: UUID): Match? = stateManager.getMatchByPlayer(playerUuid)

    fun isInMatch(playerUuid: UUID): Boolean = stateManager.isInMatch(playerUuid)

    /**
     * SERVER_STOPPING, on the server thread, before scopes are cancelled. A stop is nobody's fault,
     * so no result is applied: players in a match are put back where they queued from (otherwise
     * the restart logs them in inside the arena, because saved positions live only in memory), and
     * the matches are dropped so the disconnects that follow cannot hand out DISCONNECT losses.
     */
    fun onServerStopping() {
        val matches = stateManager.getAllMatches()
        if (matches.isEmpty()) return
        CobbleRankedMod.logger.info("[BattleCoordinator] Server stopping with ${matches.size} match(es) open — returning players, no result applied")
        for (match in matches) {
            try {
                (match.state as? MatchState.InProgress)?.let {
                    TurnTimerService.cleanupBattle(it.battleId)
                    BattleTimerService.cleanupBattle(it.battleId)
                }
                match.players.forEach { player ->
                    ServiceLocator.server?.playerManager?.getPlayer(player.uuid)?.let { PositionService.restoreNow(it) }
                    RestrictionService.clear(player.uuid)
                    PositionService.clear(player.uuid)
                }
                stateManager.unregister(match.id)
                closes.forget(match.id)
                AbandonoSala.olvida(match.id)
                com.gashi.cobbleranked.feature.battle.MatchAbsence.take(match.id)
                arenaManager.setInUse(match.arena.name, false)
                matchTeams.remove(match.id)
                matchBattles.remove(match.id).also { battleStartTimes.remove(match.id) }
                    .also { com.gashi.cobbleranked.feature.telemetry.MatchCapture.retire(it) }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[BattleCoordinator] Shutdown cleanup failed for match ${match.id}: ${e.message}", e)
            }
        }
    }

    /** True while endMatch is applying this match's result (it is still registered meanwhile). */
    fun isEnding(matchId: UUID): Boolean = closes.isEnding(matchId)

    /**
     * Teleport players to arena and run 5-second countdown.
     * Called after both players click Ready in MatchReadyGui.
     */
    private suspend fun teleportAndCountdown(match: Match): Boolean {
        lastArenaFailReason = null
        val players = match.players.mapNotNull { getPlayer(it.uuid) }
        if (players.size != match.players.size) {
            lastArenaFailReason = "a player went offline before teleport"
            com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id)
            return false
        }

        val config = ServiceLocator.config.battle

        // Teleport players to arena positions (use arena's world, not player's current world)
        val arenaWorldKey = RegistryKey.of(RegistryKeys.WORLD, match.arena.world)
        val arenaWorld = ServiceLocator.server?.getWorld(arenaWorldKey)
        if (arenaWorld == null) {
            CobbleRankedMod.logger.error("[BattleCoordinator] Arena world not found / not loaded: '${match.arena.world}' (arena '${match.arena.name}'). Check the world exists and is loaded at runtime.")
            lastArenaFailReason = "arena world '${match.arena.world}' is not loaded"
            return false
        }

        if (!ensureAtArenaPositions(match, maxWaitMs = 10_000)) {
            CobbleRankedMod.logger.error("[BattleCoordinator] Players did not reach their spots in arena '${match.arena.name}' (world '${match.arena.world}') after teleport. Check the arena positions/world.")
            lastArenaFailReason = "could not teleport players into arena '${match.arena.name}'"
            return false
        }

        // 5-second countdown with title and sound
        val countdownSeconds = config.timers.countdownSeconds
        for (i in countdownSeconds downTo 1) {
            // Check if players are still online
            val currentPlayers = match.players.mapNotNull { getPlayer(it.uuid) }
            if (currentPlayers.size != match.players.size) {
                lastArenaFailReason = "a player went offline during the countdown"
                com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id)
                return false
            }

            // Calculate pitch (1.0 to 2.0, increasing each second)
            val pitch = 1.0f + (0.2f * (countdownSeconds - i + 1))

            // Show title with countdown
            ServiceLocator.server?.execute {
                val titlePacket = TitleS2CPacket(
                    LangService.getText("match_countdown", "{match_countdown_seconds}" to i.toString())
                )
                val subtitlePacket = SubtitleS2CPacket(
                    LangService.getText("match_countdown_subtitle")
                )
                currentPlayers.forEach { player ->
                    if (!player.isRemoved) {
                        player.networkHandler.sendPacket(titlePacket)
                        player.networkHandler.sendPacket(subtitlePacket)
                    }
                }

                // Play countdown sound with increasing pitch
                currentPlayers.forEach { player ->
                    com.gashi.cobbleranked.presentation.util.SoundUtil.playSound(
                        player,
                        ServiceLocator.config.sounds.queue.readyCountdown.copy(pitch = pitch)
                    )
                }
            }

            delay(1000)
        }

        return true
    }

    /**
     * Teleports each player to their own spot in the arena and returns only once BOTH are standing there
     * (right world, within [ARRIVAL_RADIUS] blocks) on two consecutive checks, re-issuing the teleport for
     * anyone who is not. False if that does not happen within [maxWaitMs] or a player goes offline.
     *
     * Checking the world alone was not enough: a player already in the arena dimension counted as arrived
     * wherever they stood, and on the global queue a travelling player is moved again by CustomCoreSCC a few
     * ticks after joining (it restores their last position in that region). Two consecutive good checks catch
     * that late move. Re-issuing is idempotent and also self-heals the Arclight cross-world teleport that is
     * sometimes dropped on a cold chunk.
     */
    suspend fun ensureAtArenaPositions(match: Match, maxWaitMs: Long): Boolean {
        val server = ServiceLocator.server ?: return false
        val arenaWorldKey = RegistryKey.of(RegistryKeys.WORLD, match.arena.world)
        val arenaWorld = server.getWorld(arenaWorldKey) ?: return false
        val deadline = System.currentTimeMillis() + maxWaitMs
        // A match that is closing must never pull its players back into the arena.
        fun stillOpen() = stateManager.getMatch(match.id) != null && !closes.isEnding(match.id)
        var goodChecks = 0
        while (System.currentTimeMillis() < deadline) {
            if (!stillOpen()) return false
            val inPlace = java.util.concurrent.CompletableFuture<Boolean>()
            server.execute {
                if (!stillOpen()) {
                    inPlace.complete(false)
                    return@execute
                }
                var all = true
                match.players.forEachIndexed { index, mp ->
                    val p = getPlayer(mp.uuid)
                    if (p == null) {
                        all = false
                        return@forEachIndexed
                    }
                    val pos = if (index % 2 == 0) match.arena.player1Pos else match.arena.player2Pos
                    val there = p.world.registryKey == arenaWorldKey &&
                        p.squaredDistanceTo(pos.x, pos.y, pos.z) <= ARRIVAL_RADIUS * ARRIVAL_RADIUS
                    if (!there) {
                        all = false
                        // The restriction level is already ARENA at this point, so without the guard
                        // TeleportMixin would block our OWN arena entry and no match could start.
                        com.gashi.cobbleranked.feature.restriction.TeleportGuard.allowing(mp.uuid) {
                            p.teleport(arenaWorld, pos.x, pos.y, pos.z, setOf(), pos.yaw, pos.pitch)
                        }
                    }
                }
                inPlace.complete(all)
            }
            val ok = try {
                withTimeoutOrNull(2_000) { inPlace.await() } ?: false
            } catch (_: Exception) {
                false
            }
            if (match.players.any { getPlayer(it.uuid) == null }) { com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id); return false }
            goodChecks = if (ok) goodChecks + 1 else 0
            if (goodChecks >= 2) return true
            delay(250)
        }
        return false
    }

    /**
     * Server thread only. True when the match is still open and every player is online, in the arena world
     * and within [ARRIVAL_RADIUS] of their own spot right now. Used inside the battle-creation task.
     */
    fun atArenaPositionsNow(match: Match): Boolean {
        if (stateManager.getMatch(match.id) == null || closes.isEnding(match.id)) return false
        val arenaWorldKey = RegistryKey.of(RegistryKeys.WORLD, match.arena.world)
        return match.players.withIndex().all { (index, mp) ->
            val p = getPlayer(mp.uuid) ?: return@all false
            val pos = if (index % 2 == 0) match.arena.player1Pos else match.arena.player2Pos
            p.world.registryKey == arenaWorldKey &&
                p.squaredDistanceTo(pos.x, pos.y, pos.z) <= ARRIVAL_RADIUS * ARRIVAL_RADIUS
        }
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(uuid)

    private companion object {
        /** How far (blocks) from their arena spot a player may stand and still count as "in position". */
        const val ARRIVAL_RADIUS = 1.5
    }
}
