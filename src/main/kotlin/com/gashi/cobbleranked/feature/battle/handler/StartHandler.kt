package com.gashi.cobbleranked.feature.battle.handler

import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchState
import com.gashi.cobbleranked.core.model.match.MatchType
import com.gashi.cobbleranked.feature.battle.BattleTimerService
import com.gashi.cobbleranked.feature.battle.PlayerTimerService
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.cobblemon.CobblemonBattleAdapter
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
    private val musicConfig get() = ServiceLocator.config.sounds.music

    suspend fun handle(match: Match, teams: Map<UUID, List<Pokemon>>): UUID? {
        val players = match.players.mapNotNull { getPlayer(it.uuid) }
        if (players.size < 2) return null

        val minTeamSize = match.format.getEffectiveSelectCount()
        for (player in players) {
            val team = teams[player.uuid]
            if (team != null) {
                val result = TeamValidator.validate(team, match.format, minTeamSize)
                if (!result.isValid) {
                    CobbleRankedMod.logger.warn("[StartHandler] Player ${player.name.string} has invalid team: ${result.errors.joinToString { it.reason }}")
                    player.sendMessage(LangService.getText(
                        "queue_error_validation_detail",
                        "{reason}" to result.errors.first().reason
                    ))
                    return null
                }
            }
        }

        val avgElo = match.players.map { it.elo }.average().toInt()

        val formatConfig = ServiceLocator.seasonManager?.currentPreset?.getFormat(match.format)
        val timerMinutes = formatConfig?.matchDuration ?: 15

        delay(config.timers.startDelays.leadGuiCloseMs)

        val titlePacket = TitleS2CPacket(LangService.getText("battle_start_title"))
        val subtitlePacket = SubtitleS2CPacket(
            LangService.getText("battle_start_subtitle", "{timer_minutes}" to timerMinutes.toString())
        )
        val fadePacket = TitleFadeS2CPacket(5, 40, 5)

        players.forEach { player ->
            if (!player.isRemoved) {
                player.networkHandler.sendPacket(fadePacket)
                player.networkHandler.sendPacket(subtitlePacket)
                player.networkHandler.sendPacket(titlePacket)
            }
            stopTeamSelectionMusic(player)
        }

        delay(config.timers.startDelays.titleDisplayMs)

        players.forEach { player ->
            if (!player.isRemoved) {
                player.sendMessage(
                    LangService.getText("battle_time_limit_notification", "{timer_minutes}" to timerMinutes.toString())
                )
            }
        }

        if (formatConfig?.sleepClause == true) {
            val sleepNotice = LangService.getText("clause_sleep_notice")
            players.forEach { player -> if (!player.isRemoved) player.sendMessage(sleepNotice) }
        }
        if (formatConfig?.endlessBattleClause == true) {
            val endlessNotice = LangService.getText("clause_endless_notice")
            players.forEach { player -> if (!player.isRemoved) player.sendMessage(endlessNotice) }
        }

        val allOnline = players.all { getPlayer(it.uuid) != null }
        if (!allOnline) return null

        if (ServiceLocator.crossServerManager?.isEnabled == true) {
            delay(config.timers.startDelays.crossServerPacketSyncMs)
        } else {
            delay(config.timers.startDelays.singleServerPaddingMs)
        }

        // Random battles use the randbats level (no cap); regular formats apply levelCap.
        val levelCap = if (match.format.isRandomBattle) null else formatConfig?.levelCap

        val startTime = System.currentTimeMillis()
        val battleId = battleAdapter.startBattleOnMainThread(
            player1 = players[0],
            player2 = players[1],
            team1 = teams[players[0].uuid] ?: emptyList(),
            team2 = teams[players[1].uuid] ?: emptyList(),
            format = match.format,
            levelCap = levelCap
        )
        val duration = System.currentTimeMillis() - startTime
        if (duration > 5000) {
            CobbleRankedMod.logger.warn("[StartHandler] Battle start took ${duration}ms for match ${match.id} - this may indicate Cobblemon issues")
        }

        if (battleId == null) {
            CobbleRankedMod.logger.error("[StartHandler] Failed to start battle for match ${match.id}")
            return null
        }

        // Transition to InProgress as soon as battleId is known so the first |request| can resolve via getMatchByBattleId.
        ServiceLocator.battleStateManager.updateState(match.id, MatchState.InProgress(battleId))

        try {
            // Arclight workaround: wait for Cobblemon's InitializeInstruction so clients receive battle GUI init.
            delay(config.timers.startDelays.arclightInitMs)

            if (config.announcements.broadcastMatchStart) {
                val server = ServiceLocator.server
                if (server != null) {
                    val p1Name = players[0].name.string
                    val p2Name = players[1].name.string
                    val broadcastKey = if (match.type == MatchType.CASUAL) "match_started_broadcast_casual" else "match_started_broadcast"
                    val broadcastMessage = LangService.getText(
                        broadcastKey,
                        "{player1}" to p1Name,
                        "{player2}" to p2Name
                    )
                    for (onlinePlayer in server.playerManager.playerList) {
                        onlinePlayer.sendMessage(broadcastMessage, false)
                    }
                }
            }

            // Start battle timer (overall match duration). matchDuration=0 disables it.
            if (timerMinutes > 0) {
                BattleTimerService.startTimer(
                    battleId = battleId,
                    matchId = match.id,
                    playerUuids = match.players.map { it.uuid },
                    totalSeconds = timerMinutes * 60,
                    displayMode = config.timers.matchTimerDisplay
                )
            }

            val ptSeconds = formatConfig?.playerTimerSeconds ?: 0
            if (ptSeconds > 0) {
                PlayerTimerService.startTimer(
                    battleId = battleId,
                    matchId = match.id,
                    playerUuids = match.players.map { it.uuid },
                    totalSeconds = ptSeconds,
                    incrementSeconds = formatConfig?.playerTimerIncrement ?: 0,
                    tieBreakSystem = formatConfig?.playerTimerTieBreak
                        ?: com.gashi.cobbleranked.infrastructure.config.model.TieBreakSystem.TIME
                )
            }

            // Play battle music AFTER battle starts so Cobblemon's default music is overridden.
            delay(config.timers.startDelays.battleMusicMs)
            players.forEach { player ->
                if (!player.isRemoved) {
                    playBattleMusic(player, avgElo)
                }
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[StartHandler] Post-start setup failed (non-fatal; battle will continue): ${e.message}", e)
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
