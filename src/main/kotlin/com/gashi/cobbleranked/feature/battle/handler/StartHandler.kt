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

    suspend fun handle(match: Match, teams: Map<UUID, List<Pokemon>>): UUID? {
        val players = match.players.mapNotNull { getPlayer(it.uuid) }
        if (players.size < 2) return null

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
        if (!allOnline) return null

        val levelCap = formatConfig?.levelCap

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
            formatConfig = formatConfig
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

        // Start battle timer (overall match duration limit)
        BattleTimerService.startTimer(
            battleId = battleId,
            matchId = match.id,
            playerUuids = match.players.map { it.uuid },
            totalSeconds = timerMinutes * 60
        )

        // Arm the per-player chess-clock (anti-stall). A player who exhausts their own thinking
        // budget loses DECISIVELY (TieBreakSystem.TIME) before the shared match clock can be dragged
        // to a favorable HP-snapshot tie — so stalling on the move screen OR the forced-switch screen
        // is strictly self-harming. Disabled when playerTimer <= 0.
        // Safe to arm here: the match state is still MatchState.Starting throughout this handler, so
        // no turn timer / onTurnStart can have fired yet (BattleCoordinator flips InProgress only
        // AFTER handle() returns). The clock is therefore guaranteed active before the first turn.
        if (formatConfig != null && formatConfig.playerTimer > 0) {
            // effectivePlayerTimer() clamps the budget to something the match can actually burn
            // through. The configured 900s needed ~1170s of wall time against a 900s match cap, so
            // the clock could never reach zero and the "you lose on time" rule never fired once in
            // production. See FormatConfig.effectivePlayerTimer.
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
