package com.gashi.cobbleranked.feature.battle.handler

import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.feature.battle.BattleTimerService
import com.gashi.cobbleranked.feature.battle.PlayerTimerService
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.cobblemon.CobblemonBattleAdapter
import com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem
import com.gashi.cobbleranked.feature.validation.TeamValidator
import kotlinx.coroutines.delay
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket
import net.minecraft.network.packet.s2c.play.TitleS2CPacket
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID

class StartHandler(
    private val battleAdapter: CobblemonBattleAdapter
) {
    private val config get() = ServiceLocator.config.battle
    private val musicConfig get() = ServiceLocator.config.music

    /**
     * @param onBattleCreated called on the server thread in the same tick the Cobblemon battle is
     *        created; returns false when the match is no longer registered, in which case the
     *        battle is ended immediately and this returns null.
     */
    suspend fun handle(
        match: Match,
        teams: Map<UUID, List<Pokemon>>,
        onBattleCreated: (UUID) -> Boolean = { true }
    ): UUID? {
        val players = match.players.mapNotNull { getPlayer(it.uuid) }
        if (players.size < 2) { com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id); return null }
        // Anti win-trading: the IPs the two players actually fought from (a reconnect before the end
        // must not change the same-IP verdict).
        com.gashi.cobbleranked.feature.battle.WinTradeGuard.captureMatchIps(match.id, players)

        // NOTE: Teleport and countdown already done in BattleCoordinator.teleportAndCountdown()
        // Players are already in arena when this handler is called

        // Validate teams before starting battle
        // Use selectCount as minTeamSize since teams were already picked in TeamSelectionHandler
        val minTeamSize = match.format.getEffectiveSelectCount()
        for (player in players) {
            val team = teams[player.uuid]
            if (team != null) {
                val result = TeamValidator.validate(team, match.format, minTeamSize)
                if (!result.isValid) {
                    // Show the SPECIFIC reason instead of the generic "banned items" message —
                    // most failures here are NOT banned items (e.g. INSUFFICIENT_POKEMON when the
                    // selected team is under the required size, species/item clause, etc.). The
                    // generic message made every such failure look like a banned-item problem.
                    val reason = result.errors.firstOrNull()?.reason
                        ?: LangService.getColored("validation_failed_banned_items")
                    CobbleRankedMod.logger.warn("[StartHandler] Player ${player.name.string} has invalid team (size=${team.size}, minRequired=$minTeamSize): ${result.errors.joinToString { it.reason }}")
                    player.sendMessage(LangService.getText("queue_error_validation_detail", "{reason}" to reason))
                    return null
                }
            }

            // Banned items (potions, revives, X items, Dynamax Band, Z-Ring...). Checked HERE as the last gate
            // because the queue check is not the only way in: a player could queue clean and pick one up
            // while waiting. Ranked and casual (random battles keep their own rules).
            if (match.type != com.gashi.cobbleranked.core.model.match.MatchType.RANDOM) {
                val devices = com.gashi.cobbleranked.feature.queue.BannedInventory.carried(player, match.format)
                if (devices.isNotEmpty()) {
                    val list = devices.joinToString(", ")
                    CobbleRankedMod.logger.warn("[StartHandler] Player ${player.name.string} carries banned items: $list — match cancelled")
                    player.sendMessage(LangService.getText(
                        "queue_error_validation_detail",
                        "{reason}" to "Llevas objetos prohibidos en este combate: $list. Guárdalos para poder jugar."
                    ))
                    return null
                }
            }
        }

        // Calculate average Elo for music selection
        val avgElo = match.players.map { it.elo }.average().toInt()

        // Get battle timer from format-specific config
        val formatConfig = ServiceLocator.seasonManager?.currentPreset?.getFormat(match.format)
        val timerMinutes = formatConfig?.matchDuration ?: 15

        // ===== Battle Start Ceremony =====

        // Wait for lead selection GUI to close completely
        delay(500)

        // Show battle start title to all players
        val titlePacket = TitleS2CPacket(LangService.getText("battle_start_title"))
        val subtitlePacket = SubtitleS2CPacket(
            LangService.getText("battle_start_subtitle", "{timer_minutes}" to timerMinutes.toString())
        )
        val fadePacket = TitleFadeS2CPacket(5, 40, 5) // 0.25s fadeIn, 2s stay, 0.25s fadeOut

        players.forEach { player ->
            if (!player.isRemoved) {
                player.networkHandler.sendPacket(fadePacket)
                player.networkHandler.sendPacket(subtitlePacket)
                player.networkHandler.sendPacket(titlePacket)
            }
            // Stop team selection music (battle music will be played after battle starts)
            stopTeamSelectionMusic(player)
        }

        // Wait for title display
        delay(1500)

        // Send time limit notification
        players.forEach { player ->
            if (!player.isRemoved) {
                player.sendMessage(
                    LangService.getText("battle_time_limit_notification", "{timer_minutes}" to timerMinutes.toString())
                )
            }
        }

        // Final delay before battle starts
        delay(500)

        // Verify both players are still online before starting battle
        val allOnline = players.all { getPlayer(it.uuid) != null }
        if (!allOnline) { com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id); return null }
        // An admin forceend or a disconnect may have closed the match during the ceremony above.
        if (ServiceLocator.battleStateManager.getMatch(match.id) == null) return null

        // The battle is only created with both players on their own arena spot (re-teleporting anyone who
        // walked off during the ceremony). Checked here, after the last delay, so nothing can move them before
        // the battle exists. If it cannot be achieved the match is cancelled without penalty.
        if (!ServiceLocator.battleCoordinator.ensureAtArenaPositions(match, maxWaitMs = 8_000)) {
            CobbleRankedMod.logger.warn("[StartHandler] Players not at their arena spots for match ${match.id}; not starting the battle")
            return null
        }

        val levelCap = formatConfig?.levelCap

        // Clocks are armed inside the creation callback, on the server thread, BEFORE the battle
        // becomes tracked (InProgress): the first turn request can only be dispatched on a later
        // tick, so the chess clock is guaranteed to exist when turn 1 arms its timer.
        val startClocks: (UUID) -> Unit = { battleId ->
            // Overall match duration limit
            BattleTimerService.startTimer(
                battleId = battleId,
                matchId = match.id,
                playerUuids = match.players.map { it.uuid },
                totalSeconds = timerMinutes * 60
            )
            // Per-player chess clock (anti-stall): a player who exhausts their own thinking budget
            // loses decisively. effectivePlayerTimer() clamps the budget to something the match can
            // actually burn through (the configured 900s needed ~1170s against a 900s match cap, so
            // the lose-on-time rule never fired). Disabled when playerTimer <= 0.
            if (formatConfig != null && formatConfig.playerTimer > 0) {
                val budget = formatConfig.effectivePlayerTimer()
                if (budget != formatConfig.playerTimer) {
                    CobbleRankedMod.logger.warn(
                        "[PlayerTimer] playerTimer=${formatConfig.playerTimer}s es inalcanzable con " +
                            "turnTimer=${formatConfig.turnTimer}s, incremento=${formatConfig.playerTimerIncrement}s y " +
                            "matchDuration=${formatConfig.matchDuration}min — recortado a ${budget}s para que la " +
                            "derrota por tiempo pueda ocurrir de verdad."
                    )
                }
                PlayerTimerService.startTimer(
                    battleId = battleId,
                    matchId = match.id,
                    playerUuids = match.players.map { it.uuid },
                    totalSeconds = budget,
                    incrementSeconds = formatConfig.playerTimerIncrement,
                    tieBreakSystem = formatConfig.playerTimerTieBreak
                )
            }
        }

        // Track battle start timing for debugging slow starts
        val startTime = System.currentTimeMillis()
        val battleId = battleAdapter.startBattleOnMainThread(
            player1 = players[0],
            player2 = players[1],
            team1 = teams[players[0].uuid] ?: emptyList(),
            team2 = teams[players[1].uuid] ?: emptyList(),
            format = match.format,
            levelCap = levelCap,
            // Necesario para aplicar los baneos de formas (Mega/Z/Dynamax/Gmax/Tera) de ESTE formato.
            formatConfig = formatConfig,
            // Final check in the very task that creates the battle: nothing can move them in between.
            precheck = { ServiceLocator.battleCoordinator.atArenaPositionsNow(match) },
            onCreated = { id ->
                startClocks(id)
                val tracked = onBattleCreated(id)
                if (!tracked) {
                    BattleTimerService.cleanupBattle(id)
                    PlayerTimerService.stopTimer(id)
                }
                tracked
            }
        )
        val duration = System.currentTimeMillis() - startTime
        if (duration > 5000) {
            CobbleRankedMod.logger.warn("[StartHandler] Battle start took ${duration}ms for match ${match.id} - this may indicate Cobblemon issues")
        }

        if (battleId == null) {
            CobbleRankedMod.logger.error("[StartHandler] Failed to start battle for match ${match.id}")
            return null
        }

        // Broadcast match start to all online players (configurable)
        if (config.announcements.broadcastMatchStart) {
            val server = ServiceLocator.server
            if (server != null) {
                val p1Name = players[0].name.string
                val p2Name = players[1].name.string
                val broadcastMessage = LangService.getText(
                    "match_started_broadcast",
                    "{player1}" to p1Name,
                    "{player2}" to p2Name
                )
                for (onlinePlayer in server.playerManager.playerList) {
                    onlinePlayer.sendMessage(broadcastMessage, false)
                }
            }
        }

        // Play battle music AFTER battle starts
        // 1-second delay ensures Cobblemon's default music is overridden
        delay(1000)
        players.forEach { player ->
            if (!player.isRemoved) {
                playBattleMusic(player, avgElo)
            }
        }

        return battleId
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(uuid)

    private fun stopTeamSelectionMusic(player: ServerPlayerEntity) {
        if (!musicConfig.enabled) return
        MusicService.stop(player)
    }

    private fun playBattleMusic(player: ServerPlayerEntity, avgElo: Int) {
        if (!musicConfig.enabled) return
        val entry = musicConfig.battleMusic
            .find { it.matches(avgElo) }
            ?.randomMusic() ?: return
        MusicService.play(player, entry.music, entry.volume, entry.pitch)
    }
}
