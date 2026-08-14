package com.gashi.cobbleranked.feature.battle.handler

import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.api.event.CobbleRankedEvents
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.core.model.match.MatchType
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.player.PlayerStats
import com.gashi.cobbleranked.core.model.stats.BattlePokemonSnapshot
import com.gashi.cobbleranked.core.model.stats.BattleRecord
import com.gashi.cobbleranked.core.repository.FormatStatsRepository
import com.gashi.cobbleranked.core.repository.PlayerStatsRepository
import com.gashi.cobbleranked.core.service.Glicko2Service
import com.gashi.cobbleranked.core.service.DailyEloTracker
import com.gashi.cobbleranked.core.service.RatingService
import com.gashi.cobbleranked.feature.arena.PositionService
import com.gashi.cobbleranked.feature.leaderboard.LeaderboardCache
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.crossserver.CrossServerManager
import com.gashi.cobbleranked.presentation.util.SoundUtil
import com.google.gson.Gson
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket
import net.minecraft.network.packet.s2c.play.TitleS2CPacket
import net.minecraft.registry.RegistryKey
import net.minecraft.registry.RegistryKeys
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundCategory
import net.minecraft.util.Identifier
import java.time.Instant
import java.util.UUID

class EndHandler(
    private val playerStatsRepo: PlayerStatsRepository,
    private val formatStatsRepo: FormatStatsRepository
) {
    private val config get() = ServiceLocator.config.battle

    suspend fun handle(match: Match, result: MatchResult, teams: Map<UUID, List<Pokemon>> = emptyMap()) {
        val seasonName = ServiceLocator.getCurrentSeasonName()
        val isRanked = match.type == MatchType.RANKED

        val winnerUuid = result.winnerUuids.firstOrNull()
        val loserUuid = result.loserUuids.firstOrNull()

        if (winnerUuid == null || loserUuid == null || winnerUuid == loserUuid) {
            handleDraw(match, result.reason)
            return
        }

        var winnerEloChange = 0
        var loserEloChange = 0

        if (isRanked) {
            val winnerStats = formatStatsRepo.find(winnerUuid, match.format, seasonName)
                ?: FormatStats(winnerUuid, match.format, seasonName)
            val loserStats = formatStatsRepo.find(loserUuid, match.format, seasonName)
                ?: FormatStats(loserUuid, match.format, seasonName)

            val winnerPlayerStats = playerStatsRepo.find(winnerUuid)
            val loserPlayerStats = playerStatsRepo.find(loserUuid)
            val winnerDays = winnerPlayerStats?.lastPlayedAt?.let {
                java.time.Duration.between(it, Instant.now()).toDays().toInt()
            } ?: 0
            val loserDays = loserPlayerStats?.lastPlayedAt?.let {
                java.time.Duration.between(it, Instant.now()).toDays().toInt()
            } ?: 0
            val winnerRating = Glicko2Service.decayRD(winnerStats.toGlickoRating(), winnerDays)
            val loserRating = Glicko2Service.decayRD(loserStats.toGlickoRating(), loserDays)

            val (winnerChange, loserChange) = RatingService.calculate(
                winnerRating, loserRating, winnerStats.matches, loserStats.matches, winnerStats.currentStreak
            )
            winnerEloChange = winnerChange.displayChange
            loserEloChange = loserChange.displayChange

            val cappedWinnerGain = DailyEloTracker.recordGain(winnerUuid, match.format, winnerEloChange)
            val adjustedWinnerChange = if (cappedWinnerGain < winnerEloChange) {
                CobbleRankedMod.logger.info("[EndHandler] Daily Elo cap applied for $winnerUuid: ${winnerEloChange} -> $cappedWinnerGain")
                winnerChange.copy(
                    newRating = winnerChange.newRating.copy(rating = (winnerStats.elo + cappedWinnerGain).toDouble()),
                    displayChange = cappedWinnerGain
                )
            } else {
                winnerChange
            }
            winnerEloChange = cappedWinnerGain

            updateStats(winnerUuid, match, isWin = true, isFlee = false, winnerStats, adjustedWinnerChange)
            val isFlee = result.reason == EndReason.FORFEIT || result.reason == EndReason.DISCONNECT
            updateStats(loserUuid, match, isWin = false, isFlee = isFlee, loserStats, loserChange)

            if (isFlee) {
                val fleePenaltyConfig = config.competitive.fleePenalty
                if (fleePenaltyConfig.enabled) {
                    val newFleeCount = loserStats.fleeCount + 1
                    var penaltyMinutes = fleePenaltyConfig.getPenaltyMinutes(newFleeCount)
                    val earlyForfeitCfg = config.competitive.earlyForfeit
                    val isEarlyForfeit = earlyForfeitCfg.enabled && result.turnCount < earlyForfeitCfg.maxTurns
                    if (isEarlyForfeit) {
                        penaltyMinutes = (penaltyMinutes * earlyForfeitCfg.penaltyMultiplier).toInt()
                    }
                    if (penaltyMinutes > 0) {
                        ServiceLocator.queueManager.addFleePenalty(loserUuid, penaltyMinutes * 60L)
                        CobbleRankedMod.logger.info("[EndHandler] Applied flee penalty to $loserUuid: ${penaltyMinutes}min (fleeCount=$newFleeCount, turn=${result.turnCount}${if (isEarlyForfeit) ", early" else ""})")
                    }
                }
            }

            LeaderboardCache.invalidate(match.format)
            ServiceLocator.crossServerManager?.publishCacheInvalidation(match.format)

            if (teams.isNotEmpty() && !match.format.isRandomBattle) {
                recordUsageStats(match.format, seasonName, winnerStats.elo, loserStats.elo, teams, result.winnerUuids)
            }
        }

        if (teams.isNotEmpty()) {
            try {
                val apiSync = ServiceLocator.apiSyncService
                if (apiSync != null) {
                    val eloData = mutableMapOf<UUID, Pair<Int, Int>>()
                    if (isRanked) {
                        val winnerEloBefore = formatStatsRepo.find(winnerUuid, match.format, seasonName)?.let { it.elo - winnerEloChange } ?: 1000
                        val loserEloBefore = formatStatsRepo.find(loserUuid, match.format, seasonName)?.let { it.elo - loserEloChange } ?: 1000
                        eloData[winnerUuid] = (winnerEloBefore to winnerEloChange)
                        eloData[loserUuid] = (loserEloBefore to loserEloChange)
                    }
                    apiSync.pushBattleReplay(match, result, teams)
                    if (eloData.isNotEmpty()) {
                        apiSync.pushMatchResult(match, result, teams, eloData)
                    }
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[API] Failed to push battle data: ${e.message}", e)
            }
        }

        match.players.forEach { player ->
            ServiceLocator.queueManager.addMatchCooldown(player.uuid, config.cooldowns.matchCooldownSeconds)
        }

        val winnerName = getPlayer(winnerUuid)?.name?.string ?: "???"
        val loserName = getPlayer(loserUuid)?.name?.string ?: "???"
        if (config.announcements.broadcastMatchResult) {
            broadcastMatchResult(winnerName, loserName, match.type == MatchType.CASUAL)
        }

        match.players.forEach { player ->
            getPlayer(player.uuid)?.let { MusicService.stopAll(it) }
        }

        val winner = getPlayer(winnerUuid)
        val loser = getPlayer(loserUuid)
        sendVictoryDefeatTitles(winner, loser)

        val winnerDefeatedCount = result.faintedCounts[winnerUuid] ?: 0
        val loserDefeatedCount = result.faintedCounts[loserUuid] ?: 0
        val crossServerManager = ServiceLocator.crossServerManager
        val isBattleServer = crossServerManager?.isEnabled != true || crossServerManager.isBattleServer()
        // Both match types are reported; missions.yaml decides which ones a mission counts.
        if (isBattleServer) {
            getPlayer(winnerUuid)?.let { player ->
                ServiceLocator.missionService.recordMatch(player, won = true, match.format, teams[winnerUuid] ?: emptyList(), winnerDefeatedCount, isRanked)
            }
            getPlayer(loserUuid)?.let { player ->
                ServiceLocator.missionService.recordMatch(player, won = false, match.format, teams[loserUuid] ?: emptyList(), loserDefeatedCount, isRanked)
            }
        }

        // Discord webhook (battle server only).
        if (isBattleServer) {
            val discordCfg = ServiceLocator.config.main.discord
            val shouldNotify = if (isRanked) discordCfg.events.matchResultRanked else discordCfg.events.matchResultCasual
            if (shouldNotify) {
                val matchType = if (isRanked) "Ranked" else "Casual"
                val discordSeason = ServiceLocator.seasonManager?.currentSeason?.name ?: "Unknown"
                ServiceLocator.modScope.launch {
                    com.gashi.cobbleranked.infrastructure.discord.DiscordWebhookService.sendMatchResult(
                        winnerName, loserName,
                        match.format.displayName,
                        matchType,
                        result.reason.name,
                        winnerEloChange,
                        loserEloChange,
                        discordSeason
                    )
                }
            }
        }

        val isCrossServerBattle = crossServerManager?.isEnabled == true && crossServerManager.isBattleServer()

        if (isCrossServerBattle) {
            val crossServer = crossServerManager!!
            val winnerOrigin = crossServer.getPlayerOriginServer(winnerUuid).orEmpty()
            val loserOrigin = crossServer.getPlayerOriginServer(loserUuid).orEmpty()

            val teamSize = teams[winnerUuid]?.size ?: 0
            val winnerAlive = teamSize - loserDefeatedCount
            val loserAlive = teamSize - winnerDefeatedCount
            val winnerTotalHp = result.hpRemaining[winnerUuid] ?: 0
            val loserTotalHp = result.hpRemaining[loserUuid] ?: 0
            val winnerCommands = config.rewards.victoryFor(match.format, isRanked)
            val loserCommands = config.rewards.defeatFor(match.format, isRanked)

            if (crossServer.shouldReturnToLobby(winnerOrigin)) {
                val (wBefore, wAfter) = eloBeforeAfter(winnerUuid, match, seasonName, winnerEloChange)
                saveBattleResultToRedis(winnerUuid, true, winnerEloChange, isRanked, wBefore, wAfter, loserAlive, winnerAlive, loserTotalHp, winnerTotalHp, winnerCommands)
            }
            if (crossServer.shouldReturnToLobby(loserOrigin)) {
                val (lBefore, lAfter) = eloBeforeAfter(loserUuid, match, seasonName, loserEloChange)
                saveBattleResultToRedis(loserUuid, false, loserEloChange, isRanked, lBefore, lAfter, winnerAlive, loserAlive, winnerTotalHp, loserTotalHp, loserCommands)
            }

            if (winnerOrigin.isEmpty()) {
                CobbleRankedMod.logger.warn("[EndHandler] No origin server found for winner $winnerUuid, player will remain on battle server")
            }
            if (loserOrigin.isEmpty()) {
                CobbleRankedMod.logger.warn("[EndHandler] No origin server found for loser $loserUuid, player will remain on battle server")
            }
        }

        delay(3000)

        if (isCrossServerBattle) {
            val crossServer = crossServerManager!!
            val winnerOrigin = crossServer.getPlayerOriginServer(winnerUuid).orEmpty()
            val loserOrigin = crossServer.getPlayerOriginServer(loserUuid).orEmpty()

            val stayingOnBattle = match.players.filter { mp ->
                !crossServer.shouldReturnToLobby(crossServer.getPlayerOriginServer(mp.uuid).orEmpty())
            }
            if (stayingOnBattle.isNotEmpty()) {
                teleportPlayersToExit(match, stayingOnBattle.map { it.uuid }.toSet())
                stayingOnBattle.forEach { mp ->
                    RestrictionService.clear(mp.uuid)
                }
                delay(2000)
                sendCrossServerStayResultMessages(
                    winner, loser, winnerUuid, loserUuid, stayingOnBattle.map { it.uuid }.toSet(),
                    isRanked, winnerEloChange, loserEloChange, match.format
                )
                stayingOnBattle.forEach { mp ->
                    crossServer.getRedisManager()?.delete("battle_result:${mp.uuid}")
                }
            }

            if (crossServer.shouldReturnToLobby(winnerOrigin) || crossServer.shouldReturnToLobby(loserOrigin)) {
                crossServer.publishMatchEnded(winnerUuid, loserUuid, winnerOrigin, loserOrigin)
                scheduleTransferFallback(match, crossServer)
            }
            return
        }

        teleportPlayersToExit(match)

        delay(2000)

        if (isRanked) {
            winner?.let { player ->
                val eloChangeText = LangService.getRaw("battle_result_elo_gain",
                    "{elo_change}" to winnerEloChange.toString())
                player.sendMessage(LangService.getText("battle_result_victory"))
                player.sendMessage(LangService.getText("battle_result_elo_change",
                    "{battle_elo_change}" to eloChangeText))
                SoundUtil.playBattleWin(player)
            }
            loser?.let { player ->
                val eloChangeText = LangService.getRaw("battle_result_elo_loss",
                    "{elo_change}" to loserEloChange.toString())
                player.sendMessage(LangService.getText("battle_result_defeat"))
                player.sendMessage(LangService.getText("battle_result_elo_change",
                    "{battle_elo_change}" to eloChangeText))
                SoundUtil.playBattleLose(player)
            }
        } else {
            winner?.let { player ->
                player.sendMessage(LangService.getText("battle_result_victory"))
                SoundUtil.playBattleWin(player)
            }
            loser?.let { player ->
                player.sendMessage(LangService.getText("battle_result_defeat"))
                SoundUtil.playBattleLose(player)
            }
        }

        winner?.let { executeRewardCommands(it, config.rewards.victoryFor(match.format, isRanked)) }
        loser?.let { executeRewardCommands(it, config.rewards.defeatFor(match.format, isRanked)) }
    }

    private fun executeRewardCommands(player: ServerPlayerEntity, commands: List<String>) {
        if (commands.isEmpty()) return
        val server = ServiceLocator.server ?: return
        val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")

        commands.forEach { cmd ->
            val processedCommand = cmd
                .replace("{player}", safeName)
                .replace("{uuid}", player.uuidAsString)
            if (!com.gashi.cobbleranked.integration.bukkit.BukkitBridge.dispatchCommand(processedCommand, player.uuid)) {
                server.commandManager.executeWithPrefix(server.commandSource, processedCommand)
            }
        }
    }

    private fun sendVictoryDefeatTitles(winner: ServerPlayerEntity?, loser: ServerPlayerEntity?) {
        val fadePacket = TitleFadeS2CPacket(5, 60, 20)

        winner?.let { player ->
            if (!player.isRemoved) {
                player.networkHandler.sendPacket(fadePacket)
                player.networkHandler.sendPacket(TitleS2CPacket(LangService.getText("battle_result_victory_title")))
            }
        }

        loser?.let { player ->
            if (!player.isRemoved) {
                player.networkHandler.sendPacket(fadePacket)
                player.networkHandler.sendPacket(TitleS2CPacket(LangService.getText("battle_result_defeat_title")))
            }
        }
    }

    private fun broadcastMatchResult(winner: String, loser: String, isCasual: Boolean) {
        val key = if (isCasual) "match_result_broadcast_casual" else "match_result_broadcast"
        val message = LangService.getText(key,
            "{winner}" to winner,
            "{loser}" to loser
        )
        ServiceLocator.server?.playerManager?.playerList?.forEach { player ->
            player.sendMessage(message, false)
        }
    }

    private suspend fun updateStats(
        uuid: UUID,
        match: Match,
        isWin: Boolean,
        isFlee: Boolean,
        formatStats: FormatStats,
        change: Glicko2Service.RatingChange,
        isDraw: Boolean = false
    ) {
        val playerStats = playerStatsRepo.find(uuid) ?: PlayerStats(uuid)
        playerStatsRepo.save(playerStats.copy(
            totalMatches = playerStats.totalMatches + 1,
            totalWins = if (isWin) playerStats.totalWins + 1 else playerStats.totalWins,
            lastPlayedAt = Instant.now()
        ))

        val oldTier = formatStats.tier
        val newStats = when {
            isWin -> formatStats.withWin(change.newRating)
            isFlee -> formatStats.withFlee(change.newRating)
            isDraw -> formatStats.withDraw(change.newRating)
            else -> formatStats.withLoss(change.newRating)
        }
        val newTier = newStats.tier
        formatStatsRepo.save(newStats)

        if (oldTier != newTier) {
            CobbleRankedEvents.RANK_CHANGED.invoker().onRankChanged(uuid, oldTier, newTier, match.format)
        }

        if (match.type == MatchType.RANKED) {
            checkAndGrantTierReward(uuid, formatStats, newStats, match)
        }
    }

    private fun teleportPlayersToExit(match: Match, onlyPlayerUuids: Set<UUID>? = null) {
        val server = ServiceLocator.server ?: return

        server.execute {
            match.players.filter { onlyPlayerUuids == null || it.uuid in onlyPlayerUuids }.forEach { player ->
                getPlayer(player.uuid)?.let { serverPlayer ->
                    PositionService.returnToExitOrOrigin(serverPlayer, match.arena)
                }
            }
        }
    }

    private fun scheduleTransferFallback(match: Match, crossServer: CrossServerManager) {
        val lobbyReturnUuids = match.players
            .filter { crossServer.shouldReturnToLobby(crossServer.getPlayerOriginServer(it.uuid).orEmpty()) }
            .map { it.uuid }
            .takeIf { it.isNotEmpty() } ?: return
        ServiceLocator.modScope.launch {
            delay(10000L)
            lobbyReturnUuids.forEach { uuid ->
                val player = getPlayer(uuid) ?: return@forEach
                if (player.isRemoved) return@forEach
                CobbleRankedMod.logger.warn("[EndHandler] Transfer fallback: ${player.name.string} still on battle server, evacuating to arena exit")
                teleportPlayersToExit(match, setOf(uuid))
                RestrictionService.clear(uuid)
            }
        }
    }

    private fun sendCrossServerStayResultMessages(
        winner: ServerPlayerEntity?,
        loser: ServerPlayerEntity?,
        winnerUuid: UUID,
        loserUuid: UUID,
        stayingUuids: Set<UUID>,
        isRanked: Boolean,
        winnerEloChange: Int,
        loserEloChange: Int,
        format: BattleFormat
    ) {
        if (isRanked) {
            winner?.takeIf { it.uuid in stayingUuids }?.let { player ->
                val eloChangeText = LangService.getRaw("battle_result_elo_gain",
                    "{elo_change}" to winnerEloChange.toString())
                player.sendMessage(LangService.getText("battle_result_victory"))
                player.sendMessage(LangService.getText("battle_result_elo_change",
                    "{battle_elo_change}" to eloChangeText))
                SoundUtil.playBattleWin(player)
                executeRewardCommands(player, config.rewards.victoryFor(format, true))
            }
            loser?.takeIf { it.uuid in stayingUuids }?.let { player ->
                val eloChangeText = LangService.getRaw("battle_result_elo_loss",
                    "{elo_change}" to loserEloChange.toString())
                player.sendMessage(LangService.getText("battle_result_defeat"))
                player.sendMessage(LangService.getText("battle_result_elo_change",
                    "{battle_elo_change}" to eloChangeText))
                SoundUtil.playBattleLose(player)
                executeRewardCommands(player, config.rewards.defeatFor(format, true))
            }
        } else {
            winner?.takeIf { it.uuid in stayingUuids }?.let { player ->
                player.sendMessage(LangService.getText("battle_result_victory"))
                SoundUtil.playBattleWin(player)
                executeRewardCommands(player, config.rewards.victoryFor(format, false))
            }
            loser?.takeIf { it.uuid in stayingUuids }?.let { player ->
                player.sendMessage(LangService.getText("battle_result_defeat"))
                SoundUtil.playBattleLose(player)
                executeRewardCommands(player, config.rewards.defeatFor(format, false))
            }
        }
    }

    private suspend fun handleDraw(match: Match, reason: EndReason) {
        CobbleRankedMod.logger.info("[EndHandler] Match ${match.id} ended with no clear winner (reason: $reason)")

        match.players.forEach { player ->
            getPlayer(player.uuid)?.let { MusicService.stopAll(it) }
        }

        match.players.forEach { player ->
            getPlayer(player.uuid)?.let { serverPlayer ->
                serverPlayer.sendMessage(LangService.getText("battle_result_draw_message"))
            }
        }

        match.players.forEach { player ->
            ServiceLocator.queueManager.addMatchCooldown(player.uuid, config.cooldowns.matchCooldownSeconds)
        }

        val drawEloChanges = if (match.type == MatchType.RANKED && ServiceLocator.config.elo.draws.applyRatingChange) {
            applyDrawRating(match)
        } else {
            emptyMap()
        }

        if (match.type == MatchType.RANKED && drawEloChanges.isEmpty()) {
            val seasonName = ServiceLocator.getCurrentSeasonName()
            match.players.forEach { player ->
                val stats = playerStatsRepo.find(player.uuid) ?: PlayerStats(player.uuid)
                playerStatsRepo.save(stats.copy(
                    totalMatches = stats.totalMatches + 1,
                    lastPlayedAt = Instant.now()
                ))
                val formatStats = formatStatsRepo.find(player.uuid, match.format, seasonName) ?: FormatStats(player.uuid, match.format, seasonName)
                formatStatsRepo.save(formatStats.withDraw(formatStats.toGlickoRating()))
            }
        }

        val crossServerManager = ServiceLocator.crossServerManager
        val isBattleServer = crossServerManager?.isEnabled != true || crossServerManager.isBattleServer()
        val isCrossServerBattle = crossServerManager?.isEnabled == true && crossServerManager.isBattleServer()

        // Discord webhook (battle server only).
        if (isBattleServer) {
            val discordCfg = ServiceLocator.config.main.discord
            val shouldNotify = if (match.type == MatchType.RANKED) discordCfg.events.matchResultRanked else discordCfg.events.matchResultCasual
            if (shouldNotify && match.players.size >= 2) {
                val p1Name = getPlayer(match.players[0].uuid)?.name?.string ?: "???"
                val p2Name = getPlayer(match.players[1].uuid)?.name?.string ?: "???"
                val matchType = if (match.type == MatchType.RANKED) "Ranked" else "Casual"
                val discordSeason = ServiceLocator.seasonManager?.currentSeason?.name ?: "Unknown"
                ServiceLocator.modScope.launch {
                    com.gashi.cobbleranked.infrastructure.discord.DiscordWebhookService.sendMatchResultDraw(
                        p1Name, p2Name,
                        match.format.displayName,
                        matchType,
                        reason.name,
                        discordSeason
                    )
                }
            }
        }

        if (isCrossServerBattle) {
            val crossServer = crossServerManager!!
            val drawSeasonName = ServiceLocator.getCurrentSeasonName()
            match.players.forEach { player ->
                val origin = crossServer.getPlayerOriginServer(player.uuid).orEmpty()
                if (crossServer.shouldReturnToLobby(origin)) {
                    val drawChange = drawEloChanges[player.uuid] ?: 0
                    val (before, after) = eloBeforeAfter(player.uuid, match, drawSeasonName, drawChange)
                    saveBattleResultToRedis(
                        player.uuid, false, drawChange, match.type == MatchType.RANKED,
                        before, after,
                        0, 0, 0, 0, emptyList(),
                        isDraw = true
                    )
                }
            }
        }

        delay(3000)

        if (isCrossServerBattle) {
            val crossServer = crossServerManager!!
            val player1 = match.players[0]
            val player2 = match.players[1]
            val player1Origin = crossServer.getPlayerOriginServer(player1.uuid).orEmpty()
            val player2Origin = crossServer.getPlayerOriginServer(player2.uuid).orEmpty()

            val stayingOnBattle = match.players.filter { mp ->
                !crossServer.shouldReturnToLobby(crossServer.getPlayerOriginServer(mp.uuid).orEmpty())
            }
            if (stayingOnBattle.isNotEmpty()) {
                teleportPlayersToExit(match, stayingOnBattle.map { it.uuid }.toSet())
                stayingOnBattle.forEach { mp ->
                    RestrictionService.clear(mp.uuid)
                }
                stayingOnBattle.forEach { mp ->
                    crossServer.getRedisManager()?.delete("battle_result:${mp.uuid}")
                }
            }

            if (crossServer.shouldReturnToLobby(player1Origin) || crossServer.shouldReturnToLobby(player2Origin)) {
                crossServer.publishMatchEnded(player1.uuid, player2.uuid, player1Origin, player2Origin)
                scheduleTransferFallback(match, crossServer)
            }
            return
        }

        teleportPlayersToExit(match)
    }

    private suspend fun applyDrawRating(match: Match): Map<UUID, Int> {
        val changes = mutableMapOf<UUID, Int>()
        if (match.players.size < 2) return changes

        val seasonName = ServiceLocator.getCurrentSeasonName()
        val p1 = match.players[0]
        val p2 = match.players[1]

        val stats1 = formatStatsRepo.find(p1.uuid, match.format, seasonName)
            ?: FormatStats(p1.uuid, match.format, seasonName)
        val stats2 = formatStatsRepo.find(p2.uuid, match.format, seasonName)
            ?: FormatStats(p2.uuid, match.format, seasonName)

        val days1 = playerStatsRepo.find(p1.uuid)?.lastPlayedAt?.let {
            java.time.Duration.between(it, Instant.now()).toDays().toInt()
        } ?: 0
        val days2 = playerStatsRepo.find(p2.uuid)?.lastPlayedAt?.let {
            java.time.Duration.between(it, Instant.now()).toDays().toInt()
        } ?: 0
        val r1 = Glicko2Service.decayRD(stats1.toGlickoRating(), days1)
        val r2 = Glicko2Service.decayRD(stats2.toGlickoRating(), days2)

        val (raw1, raw2) = RatingService.calculateDraw(r1, r2, stats1.matches, stats2.matches)

        val cap1 = DailyEloTracker.recordGain(p1.uuid, match.format, raw1.displayChange)
        val cap2 = DailyEloTracker.recordGain(p2.uuid, match.format, raw2.displayChange)
        val adj1 = if (cap1 < raw1.displayChange) raw1.copy(
            newRating = raw1.newRating.copy(rating = (stats1.elo + cap1).toDouble()),
            displayChange = cap1
        ) else raw1
        val adj2 = if (cap2 < raw2.displayChange) raw2.copy(
            newRating = raw2.newRating.copy(rating = (stats2.elo + cap2).toDouble()),
            displayChange = cap2
        ) else raw2

        updateStats(p1.uuid, match, isWin = false, isFlee = false, stats1, adj1, isDraw = true)
        updateStats(p2.uuid, match, isWin = false, isFlee = false, stats2, adj2, isDraw = true)
        LeaderboardCache.invalidate(match.format)

        changes[p1.uuid] = adj1.displayChange
        changes[p2.uuid] = adj2.displayChange

        changes.forEach { (uuid, change) ->
            if (change != 0) {
                getPlayer(uuid)?.let { player ->
                    val changeText = if (change > 0) {
                        LangService.getRaw("battle_result_elo_gain", "{elo_change}" to change.toString())
                    } else {
                        LangService.getRaw("battle_result_elo_loss", "{elo_change}" to (-change).toString())
                    }
                    player.sendMessage(LangService.getText("battle_result_elo_change", "{battle_elo_change}" to changeText))
                }
            }
        }

        return changes
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(uuid)

    private suspend fun eloBeforeAfter(uuid: UUID, match: Match, seasonName: String, eloChange: Int): Pair<Int, Int> {
        val after = formatStatsRepo.find(uuid, match.format, seasonName)?.elo ?: FormatStats.startingElo()
        return (after - eloChange) to after
    }

    private fun saveBattleResultToRedis(
        playerUuid: UUID,
        isWinner: Boolean,
        eloChange: Int,
        isRanked: Boolean,
        eloBefore: Int,
        eloAfter: Int,
        opponentAlive: Int,
        myAlive: Int,
        opponentHp: Int,
        myHp: Int,
        rewardCommands: List<String>,
        isDraw: Boolean = false
    ) {
        val crossServerManager = ServiceLocator.crossServerManager ?: return
        val redisManager = crossServerManager.getRedisManager() ?: return

        try {
            val resultKey = "battle_result:$playerUuid"
            val resultData = mapOf(
                "isWinner" to isWinner,
                "eloChange" to eloChange,
                "isRanked" to isRanked,
                "isDraw" to isDraw,
                "eloBefore" to eloBefore,
                "eloAfter" to eloAfter,
                "opponentAlive" to opponentAlive,
                "myAlive" to myAlive,
                "opponentHp" to opponentHp,
                "myHp" to myHp,
                "rewardCommands" to rewardCommands,
                "timestamp" to System.currentTimeMillis()
            )

            redisManager.set(resultKey, Gson().toJson(resultData), 300)
            CobbleRankedMod.logger.info("[CrossServer] Saved battle result to Redis for $playerUuid")
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[CrossServer] Failed to save battle result to Redis: ${e.message}", e)
        }
    }

    private suspend fun recordUsageStats(
        format: BattleFormat,
        seasonName: String,
        winnerElo: Int,
        loserElo: Int,
        teams: Map<UUID, List<Pokemon>>,
        winnerUuids: List<UUID>
    ) {
        try {
            val avgElo = (winnerElo + loserElo) / 2
            val eloTier = when {
                avgElo >= 1500 -> 1500
                avgElo >= 1300 -> 1300
                else -> 1000
            }

            val timestamp = System.currentTimeMillis()
            val repo = ServiceLocator.usageStatsRepository ?: return

            val playerUuids = teams.keys.toList()
            for ((uuid, team) in teams) {
                val teamPokemon = team.map { extractSnapshot(it) }
                val isWinner = uuid in winnerUuids
                val opponentUuid = playerUuids.firstOrNull { it != uuid } ?: UUID(0, 0)
                val record = BattleRecord(
                    seasonName = seasonName,
                    format = format.name,
                    eloTier = eloTier,
                    timestamp = timestamp,
                    pokemon = teamPokemon,
                    isWinner = isWinner,
                    playerUuid = uuid.toString(),
                    opponentUuid = opponentUuid.toString()
                )
                repo.saveBattleRecord(record)
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[UsageStats] Failed to record usage stats: ${e.message}")
        }
    }

    private fun extractSnapshot(pokemon: Pokemon): BattlePokemonSnapshot {
        return BattlePokemonSnapshot(
            species = formatSpeciesName(pokemon),
            ability = pokemon.ability.displayName,
            item = extractItemName(pokemon),
            moves = pokemon.moveSet.getMoves().mapNotNull { it?.displayName?.string },
            nature = pokemon.effectiveNature.displayName,
            evSpread = formatEvSpread(pokemon)
        )
    }

    private fun extractItemName(pokemon: Pokemon): String {
        val heldItem = pokemon.heldItem()
        if (heldItem.isEmpty) return "None"
        return heldItem.name.string
    }

    private fun formatSpeciesName(pokemon: Pokemon): String {
        val speciesName = pokemon.species.name
        val formName = pokemon.form.name
        return if (formName.equals("Normal", ignoreCase = true) || formName.isBlank()) {
            speciesName
        } else {
            "$speciesName-$formName"
        }
    }

    private fun formatEvSpread(pokemon: Pokemon): String {
        val evs = pokemon.evs
        val parts = mutableListOf<String>()
        val hp = evs.getOrDefault(com.cobblemon.mod.common.api.pokemon.stats.Stats.HP)
        val atk = evs.getOrDefault(com.cobblemon.mod.common.api.pokemon.stats.Stats.ATTACK)
        val def = evs.getOrDefault(com.cobblemon.mod.common.api.pokemon.stats.Stats.DEFENCE)
        val spa = evs.getOrDefault(com.cobblemon.mod.common.api.pokemon.stats.Stats.SPECIAL_ATTACK)
        val spd = evs.getOrDefault(com.cobblemon.mod.common.api.pokemon.stats.Stats.SPECIAL_DEFENCE)
        val spe = evs.getOrDefault(com.cobblemon.mod.common.api.pokemon.stats.Stats.SPEED)
        if (hp > 0) parts.add("$hp HP")
        if (atk > 0) parts.add("$atk Atk")
        if (def > 0) parts.add("$def Def")
        if (spa > 0) parts.add("$spa SpA")
        if (spd > 0) parts.add("$spd SpD")
        if (spe > 0) parts.add("$spe Spe")
        return if (parts.isEmpty()) "None" else parts.joinToString(" / ")
    }

    private suspend fun checkAndGrantTierReward(
        uuid: UUID,
        oldStats: FormatStats,
        newStats: FormatStats,
        match: Match
    ) {
        try {
            val rewardManager = ServiceLocator.rewardManager ?: return
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return

            val oldTier = oldStats.tier
            val newTier = newStats.tier

            if (newTier.ordinal <= oldTier.ordinal) return

            val rewardId = "rank_${newTier.name}_${seasonName}_$uuid"

            val rewardRepo = ServiceLocator.rewardRepository
            val alreadyClaimed = rewardRepo.isClaimed(uuid, rewardId)
            if (alreadyClaimed) return

            rewardManager.addRankReward(uuid, newTier.name, seasonName, match.format)

            val player = getPlayer(uuid)
            if (player != null) {
                val message = LangService.getText("tier_reward_granted", "{tier}" to newTier.displayName)
                player.sendMessage(message)
                SoundUtil.playRewardClaim(player)
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[Rewards] Failed to grant tier reward for $uuid (tier=${newStats.tier}): ${e.message}", e)
        }
    }
}
