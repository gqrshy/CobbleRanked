package com.gashi.cobbleranked.feature.battle.handler

import kotlin.math.roundToInt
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
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.util.SoundUtil
import com.google.gson.Gson
import kotlinx.coroutines.delay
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

    /**
     * Anti win-trading verdict for this match (WinTradeGuard). BattleCoordinator runs it BEFORE
     * [handle], on its own time budget, so the guard's database waits never eat into the budget
     * that applies the result and pays the rewards.
     */
    suspend fun evaluateWinTrade(
        match: Match,
        result: MatchResult,
        battleCreated: Boolean = true,
        /** Active season when the battle closed (pinned by the caller before any DB wait). */
        seasonAtClose: String? = null
    ): com.gashi.cobbleranked.feature.battle.WinTradeGuard.Verdict {
        val booking = winTradeBooking(match, result, battleCreated, seasonAtClose)
            ?: return com.gashi.cobbleranked.feature.battle.WinTradeGuard.Verdict.ALLOW
        return com.gashi.cobbleranked.feature.battle.WinTradeGuard.evaluate(
            match.id, booking, match.format, result.winnerUuids.first(), result.loserUuids.first()
        )
    }

    /** 2.4.3 · Telemetry: the season [evaluateWinTrade] books this close in (null = no booking or seasonless). */
    fun winTradeSeason(match: Match, result: MatchResult, battleCreated: Boolean, seasonAtClose: String?): String? =
        (winTradeBooking(match, result, battleCreated, seasonAtClose)
            as? com.gashi.cobbleranked.feature.battle.WinTradeGuard.Booking.InSeason)?.name

    /** Null = allowed without a booking (no distinct winner and loser: draw, no result). */
    private fun winTradeBooking(
        match: Match, result: MatchResult, battleCreated: Boolean, seasonAtClose: String?
    ): com.gashi.cobbleranked.feature.battle.WinTradeGuard.Booking? = bookingOf(
        match.type, match.seasonName, result.winnerUuids.firstOrNull(), result.loserUuids.firstOrNull(), battleCreated, seasonAtClose
    )

    companion object {
    /** Pure booking decision of the v1 guard (null = allowed without a booking). Shared with telemetry (season_v1). */
    internal fun bookingOf(
        type: MatchType, seasonName: String?, endWinner: UUID?, endLoser: UUID?, battleCreated: Boolean, seasonAtClose: String?
    ): com.gashi.cobbleranked.feature.battle.WinTradeGuard.Booking? {
        if (endWinner == null || endLoser == null || endWinner == endLoser) return null
        return when {
            // Closed before Cobblemon created the battle (a disconnect while Starting): it still
            // counts for the pair limit, but is stored seasonless so it never becomes a season
            // mark that could cost either player the season reward.
            !battleCreated -> com.gashi.cobbleranked.feature.battle.WinTradeGuard.Booking.NoSeason
            // Non-ranked: booked in the season active when the battle CLOSED (InSeason re-checks it
            // is still active in the DB under the share lock), so a close just before a season
            // change never lands as a mark in the new season.
            type != MatchType.RANKED && seasonAtClose != null ->
                com.gashi.cobbleranked.feature.battle.WinTradeGuard.Booking.InSeason(seasonAtClose)
            // No season active when it closed (between seasons): counts for the pair limit only,
            // never a mark in a season that opens afterwards.
            type != MatchType.RANKED -> com.gashi.cobbleranked.feature.battle.WinTradeGuard.Booking.NoSeason
            seasonName != null -> com.gashi.cobbleranked.feature.battle.WinTradeGuard.Booking.InSeason(seasonName)
            else -> com.gashi.cobbleranked.feature.battle.WinTradeGuard.Booking.NoSeason
        }
    }
    }

    suspend fun handle(
        match: Match,
        result: MatchResult,
        teams: Map<UUID, List<Pokemon>> = emptyMap(),
        preEvaluated: com.gashi.cobbleranked.feature.battle.WinTradeGuard.Verdict? = null
    ) {
        // A match is rated in the season it STARTED in, and only while that season is still the
        // active one. A match still running when the season closed used to be rated against
        // "Unknown" (no active season -> getCurrentSeasonName's fallback), creating ghost rows with
        // a default 1000 ELO — 8 such rows exist from the Season 2 -> 3 rollover.
        val activeSeason = ServiceLocator.seasonManager?.currentSeason?.name
        val seasonName = match.seasonName ?: ServiceLocator.getCurrentSeasonName()

        // Anti win-trading (WinTradeGuard): a pair over its daily limit, or two accounts on one IP,
        // play a voided match — no ELO, stats, missions or reward commands for either player. Every
        // match type pays victory commands (money, key), so all share the pair limit and the IP rule.
        // Evaluated BEFORE the season checks below, so its DB time never widens the gap between
        // "season still open" and the ELO write. A ranked match is booked in the season it started
        // in, anything else in the season active in the DB; the insert is tied to that season row
        // being active, so a season that already closed never gains a mark (stored seasonless).
        // Normally evaluated by BattleCoordinator before this handler (see evaluateWinTrade).
        val winTrade = preEvaluated ?: evaluateWinTrade(match, result)
        val seasonEndedMidMatch = match.type == MatchType.RANKED &&
            match.seasonName != null && match.seasonName != activeSeason
        if (seasonEndedMidMatch) {
            CobbleRankedMod.logger.warn(
                "[EndHandler] Match ${match.id} started in '${match.seasonName}' but the active season is now " +
                    "'${activeSeason ?: "none"}' — result recorded without ELO."
            )
        }
        // The in-memory season can lag behind the shared DB: another region may already have closed
        // the season (CAS on `seasons`) and be reading the final standings for rewards. Ask the DB
        // itself right before writing, so no ELO lands in a season that is already closed.
        val closedInDb = match.type == MatchType.RANKED && !seasonEndedMidMatch && try {
            ServiceLocator.seasonRepository.findCurrent()?.name != seasonName
        } catch (e: Exception) {
            // Fail closed: if the shared DB cannot confirm the season is open, do not rate.
            CobbleRankedMod.logger.warn("[EndHandler] Could not confirm season '$seasonName' is still open: ${e.message}")
            true
        }
        if (closedInDb) {
            CobbleRankedMod.logger.warn("[EndHandler] Match ${match.id}: season '$seasonName' is no longer active in the database — result recorded without ELO.")
        }
        val isRanked = match.type == MatchType.RANKED && !seasonEndedMidMatch && !closedInDb && seasonName != "Unknown"

        // FIX (audit A1): record the pair as "recent opponents" only when the match has
        // actually finished — recording at startMatch was making 2-player queues stall.
        if (match.players.size >= 2) {
            try {
                ServiceLocator.recentOpponentTracker.recordBattle(
                    match.players[0].uuid,
                    match.players[1].uuid
                )
            } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[EndHandler] Failed to record recent opponents: ${e.message}")
            }
        }

        val winnerUuid = result.winnerUuids.firstOrNull()
        val loserUuid = result.loserUuids.firstOrNull()

        // Draw scenario: no clear winner (double KO / timeout with indeterminate HP)
        if (!com.gashi.cobbleranked.feature.telemetry.MatchSnapshot.isDecisive(winnerUuid, loserUuid) || winnerUuid == null || loserUuid == null) {
            handleDraw(match, result.reason)
            return
        }

        val rated = isRanked && !winTrade.voided

        // A voided match still counts a voluntary forfeit for the queue-ban escalation
        // (fleeCount), so voiding can never be used to dodge flee penalties.
        if (isRanked && winTrade.voided && result.reason == EndReason.FORFEIT) {
            try {
                com.gashi.cobbleranked.feature.battle.WinTradeGuard.recordVoidedForfeit(loserUuid, match.format, seasonName)
            } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[EndHandler] Could not record the forfeit of voided match ${match.id}: ${e.message}")
            }
        }

        val crossServerManager = ServiceLocator.crossServerManager
        val isCrossServerBattle = crossServerManager?.isEnabled == true && crossServerManager.isBattleServer()

        // 2.4.33 · Both prizes are noted on disk BEFORE the rating is written: a stop during the pauses below keeps the
        // rating change and, with it, the prizes (the next start puts them in the mailbox). Paid once at the end.
        // Both in one call (one write of the notes): a stop never keeps one prize and drops the other.
        var reservas: Map<java.util.UUID, com.gashi.cobbleranked.feature.reward.EntregaPremios.Reserva> = emptyMap()
        var reservasEntregadas = false
        if (!winTrade.voided && !isCrossServerBattle) {
            val pedidos = listOf(winnerUuid to config.rewards.victoryCommands, loserUuid to config.rewards.defeatCommands).map { (uuid, cmds) ->
                com.gashi.cobbleranked.feature.reward.EntregaPremios.Pedido(uuid, getPlayer(uuid)?.name?.string ?: uuid.toString(), cmds)
            }
            try {
                reservas = com.gashi.cobbleranked.feature.reward.EntregaPremios.reservarPremios(pedidos)
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[EndHandler] could not reserve the prizes of match ${match.id}", e)
            }
        }
        try {

        // Store ELO changes for result display after teleport
        var winnerEloChange = 0
        var loserEloChange = 0

        if (rated) {
            // Ranked match: Calculate and apply ELO changes
            val winnerStats = formatStatsRepo.find(winnerUuid, match.format, seasonName)
                ?: FormatStats(winnerUuid, match.format, seasonName)
            val loserStats = formatStatsRepo.find(loserUuid, match.format, seasonName)
                ?: FormatStats(loserUuid, match.format, seasonName)

            // Apply RD decay for inactive players before rating calculation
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

            // Calculate rating changes using configurable rating system
            val (winnerChange, loserChange) = RatingService.calculate(
                winnerRating, loserRating, winnerStats.matches, loserStats.matches, winnerStats.currentStreak
            )
            winnerEloChange = winnerChange.displayChange
            loserEloChange = loserChange.displayChange

            // Apply daily ELO gain cap (prevents Elo farming)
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

            // Update stats in database
            updateStats(winnerUuid, match, isWin = true, isFlee = false, winnerStats, adjustedWinnerChange)
            // Solo un abandono VOLUNTARIO (/forfeit) cuenta como huida. Una DESCONEXION no debe
            // marcar fleeCount: withFlee y withLoss aplican el mismo ELO/RD, la unica diferencia es
            // el contador de huidas, que alimenta la escalada de baneos de cola 5/15/30 min
            // (MatchReadyGui.addFleePenalty). Con el 9-13% de caidas de red medido en las regiones,
            // marcar toda desconexion como huida escalaba a jugadores con mala conexion sin que
            // hubieran huido jamas.
            val isFlee = result.reason == EndReason.FORFEIT
            updateStats(loserUuid, match, isWin = false, isFlee = isFlee, loserStats, loserChange)

            // The ELO actually applied, per player. Without this a "+0" report costs an entire
            // investigation: on 2026-09-03 a top player reported winning ranked matches for +0 and
            // the logs could not say whether the match was even ranked, what the two ratings were,
            // or whether the daily cap had bitten — all of which this one line answers.
            CobbleRankedMod.logger.info(
                "[Elo] match=${match.id} formato=${match.format} tipo=${match.type} motivo=${result.reason} | " +
                    "ganador=$winnerUuid ${winnerStats.elo}->${winnerStats.elo + winnerEloChange} (${if (winnerEloChange >= 0) "+" else ""}$winnerEloChange) | " +
                    "perdedor=$loserUuid ${loserStats.elo}->${loserStats.elo + loserEloChange} ($loserEloChange) | " +
                    "hueco=${winnerStats.elo - loserStats.elo}"
            )

            // 2.4.0 · telemetry (best effort): the ELO both writes above actually stored.
            // The value updateStats saved is newRating rounded (withWin/withLoss/withFlee), floor included;
            // the delta is measured against the stored value before the match, not the displayed change.
            if (com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.capturingGen() != null) try {
                val wAfter = adjustedWinnerChange.newRating.rating.roundToInt()
                val lAfter = loserChange.newRating.rating.roundToInt()
                com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.noteElo(
                    match.id.toString(),
                    winnerUuid.toString(), wAfter, wAfter - winnerStats.elo,
                    loserUuid.toString(), lAfter, lAfter - loserStats.elo
                )
            } catch (_: Throwable) {}

            // Invalidate leaderboard cache for this format
            LeaderboardCache.invalidate(match.format)

            // Record usage statistics for ranked matches (exclude random battles as teams are not player-selected)
            if (teams.isNotEmpty() && !match.format.isRandomBattle) {
                recordUsageStats(match.format, seasonName, winnerStats.elo, loserStats.elo, teams, result.winnerUuids)
            }
        }

        // Push battle replay and match result to external API
        if (teams.isNotEmpty()) {
            try {
                val apiSync = ServiceLocator.apiSyncService
                if (apiSync != null) {
                    val eloData = mutableMapOf<UUID, Pair<Int, Int>>()
                    if (rated) {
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

        // Add match cooldown
        match.players.forEach { player ->
            ServiceLocator.queueManager.addMatchCooldown(player.uuid, config.cooldowns.matchCooldownSeconds)
        }

        // Broadcast match result to server
        if (config.announcements.broadcastMatchResult) {
            val winnerName = getPlayer(winnerUuid)?.name?.string ?: "???"
            val loserName = getPlayer(loserUuid)?.name?.string ?: "???"
            broadcastMatchResult(winnerName, loserName)
        }

        // Stop battle music for all players
        match.players.forEach { player ->
            getPlayer(player.uuid)?.let { MusicService.stopAll(it) }
        }

        // Send Victory/Defeat titles IMMEDIATELY after battle end
        // Titles are shown before any delays so players see results right away
        val winner = getPlayer(winnerUuid)
        val loser = getPlayer(loserUuid)
        sendVictoryDefeatTitles(winner, loser)
        if (winTrade.voided) {
            // Subtitle under VICTORIA/DERROTA so nobody misses that the match gave nothing.
            val sub = net.minecraft.network.packet.s2c.play.SubtitleS2CPacket(
                com.gashi.cobbleranked.feature.battle.WinTradeMessages.voidedTitle()
            )
            listOfNotNull(winner, loser).forEach { if (!it.isRemoved) it.networkHandler.sendPacket(sub) }
        }

        // Record mission progress (use faintedCounts from battle actors, not team health which is pre-battle)
        val winnerDefeatedCount = result.faintedCounts[winnerUuid] ?: 0
        val loserDefeatedCount = result.faintedCounts[loserUuid] ?: 0
        if (!winTrade.voided) {
            getPlayer(winnerUuid)?.let { player ->
                ServiceLocator.missionService.recordMatch(player, won = true, match.format, teams[winnerUuid] ?: emptyList(), winnerDefeatedCount)
            }
            getPlayer(loserUuid)?.let { player ->
                ServiceLocator.missionService.recordMatch(player, won = false, match.format, teams[loserUuid] ?: emptyList(), loserDefeatedCount)
            }
        }

        // Cross-server: Save battle result to Redis for display on origin server
        // Must be done before teleport so disconnects during transfer still show results
        if (isCrossServerBattle) {
            val teamSize = teams[winnerUuid]?.size ?: 0
            val winnerAlive = teamSize - loserDefeatedCount
            val loserAlive = teamSize - winnerDefeatedCount
            val winnerTotalHp = result.hpRemaining[winnerUuid] ?: 0
            val loserTotalHp = result.hpRemaining[loserUuid] ?: 0
            val winnerCommands = if (rated) config.rewards.victoryCommands else emptyList()
            val loserCommands = if (rated) config.rewards.defeatCommands else emptyList()
            saveBattleResultToRedis(winnerUuid, true, winnerEloChange, loserAlive, winnerAlive, loserTotalHp, winnerTotalHp, winnerCommands)
            saveBattleResultToRedis(loserUuid, false, loserEloChange, winnerAlive, loserAlive, winnerTotalHp, loserTotalHp, loserCommands)
        }

        // Wait 3 seconds for battle end processing
        delay(3000)

        // Cross-server: Publish MATCH_ENDED to trigger player return transfer
        // (Titles already sent above before delays)
        // Note: Reward commands are saved to Redis and executed on origin server after result display
        if (isCrossServerBattle) {
            // Publish MATCH_ENDED to trigger player return transfer
            // If origin server is unknown (Redis key expired), use empty string so
            // handleMatchEnded skips the transfer and keeps player on battle server
            val player1Server = crossServerManager?.getPlayerOriginServer(winnerUuid) ?: ""
            val player2Server = crossServerManager?.getPlayerOriginServer(loserUuid) ?: ""
            if (player1Server.isEmpty()) {
                CobbleRankedMod.logger.warn("[EndHandler] No origin server found for winner $winnerUuid, player will remain on battle server")
            }
            if (player2Server.isEmpty()) {
                CobbleRankedMod.logger.warn("[EndHandler] No origin server found for loser $loserUuid, player will remain on battle server")
            }
            sendWinTradeNotices(winTrade, winner, loser)
            crossServerManager?.publishMatchEnded(winnerUuid, loserUuid, player1Server, player2Server)
            return
        }

        // Local mode: Teleport players back to original position FIRST
        teleportPlayersToExit(match)

        // Wait 2 seconds after teleport before showing chat messages
        // (Titles already sent above before delays)
        delay(2000)

        // Local mode: Send result messages AFTER teleport
        if (rated) {
            winner?.let { player ->
                val eloChangeText = LangService.getColored("battle_result_elo_gain",
                    "{elo_change}" to winnerEloChange.toString())
                player.sendMessage(LangService.getText("battle_result_victory"))
                player.sendMessage(LangService.getText("battle_result_elo_change",
                    "{battle_elo_change}" to eloChangeText))
                SoundUtil.playBattleWin(player)
            }
            loser?.let { player ->
                val eloChangeText = LangService.getColored("battle_result_elo_loss",
                    "{elo_change}" to loserEloChange.toString())
                player.sendMessage(LangService.getText("battle_result_defeat"))
                player.sendMessage(LangService.getText("battle_result_elo_change",
                    "{battle_elo_change}" to eloChangeText))
                SoundUtil.playBattleLose(player)
            }
        } else {
            // Casual match: No ELO changes, just show victory/defeat messages
            winner?.let { player ->
                player.sendMessage(LangService.getText("battle_result_victory"))
                SoundUtil.playBattleWin(player)
            }
            loser?.let { player ->
                player.sendMessage(LangService.getText("battle_result_defeat"))
                SoundUtil.playBattleLose(player)
            }
        }

        sendWinTradeNotices(winTrade, winner, loser)

        // Execute reward commands (never for a voided win-trade match)
        // 2.4.32 · by UUID, online or not: a player gone by now gets the prize in the mailbox (Codex cierre 12)
        if (!winTrade.voided) {
            reservasEntregadas = true
            executeRewardCommands(winnerUuid, winner, config.rewards.victoryCommands, reservas[winnerUuid])
            executeRewardCommands(loserUuid, loser, config.rewards.defeatCommands, reservas[loserUuid])
        }
        } finally {
            // An error before the payment (a stop cancels the coroutine too): the notes stay, the pass over them (or
            // the next start) turns them into mailbox rows.
            if (!reservasEntregadas) reservas.values.forEach { com.gashi.cobbleranked.feature.reward.EntregaPremios.soltarReserva(it) }
        }
    }

    /** Explain a voided match, or warn that this was the pair's last rewarded one (WinTradeGuard). */
    private fun sendWinTradeNotices(
        v: com.gashi.cobbleranked.feature.battle.WinTradeGuard.Verdict,
        winner: ServerPlayerEntity?,
        loser: ServerPlayerEntity?
    ) {
        val c = config.antiWinTrade
        val server = ServiceLocator.server ?: return
        val players = listOfNotNull(winner, loser)
        if (v.voided) {
            server.execute {
                players.forEach { p ->
                    if (p.isRemoved) return@forEach
                    com.gashi.cobbleranked.feature.battle.WinTradeMessages
                        .voided(v, p.uuid, c.maxMatchesPerPair, c.windowHours, c.seasonRewardRetainAt)
                        .forEach { p.sendMessage(it) }
                }
            }
        } else if (v.lastRewarded) {
            server.execute {
                players.forEach { p ->
                    if (!p.isRemoved) p.sendMessage(
                        com.gashi.cobbleranked.feature.battle.WinTradeMessages.lastRewarded(c.maxMatchesPerPair, c.windowHours)
                    )
                }
            }
        }
    }

    /**
     * Execute reward commands for a player with placeholder replacement.
     * Placeholders: {player} -> player name, {uuid} -> player UUID
     */
    private fun executeRewardCommands(uuid: java.util.UUID, antes: ServerPlayerEntity?, commands: List<String>, reserva: com.gashi.cobbleranked.feature.reward.EntregaPremios.Reserva?) {
        val entrega = com.gashi.cobbleranked.feature.reward.EntregaPremios
        if (commands.isEmpty()) { reserva?.let { entrega.soltarReserva(it) }; return }
        val server = ServiceLocator.server ?: run { reserva?.let { entrega.soltarReserva(it) }; return }
        // Called from the BattleCoordinator coroutine: commands must run on the server thread (Bukkit rejects
        // async dispatch and plugins mutate state). Season, rank and milestone rewards already do this.
        // 2.4.27 · a traveller is sent home seconds later: what does not fit goes to the mailbox, never the host's floor
        fun ejecutar(actual: ServerPlayerEntity) {
            val safeName = actual.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")
            commands.map { cmd -> cmd.replace("{player}", safeName).replace("{uuid}", actual.uuidAsString) }.forEach {
                try {
                    com.gashi.cobbleranked.integration.arclight.CommandExecutor.execute(server, it)
                } catch (e: Exception) {
                    com.gashi.cobbleranked.CobbleRankedMod.logger.error("[Rewards] end-of-battle command failed: $it", e)
                }
            }
        }
        server.execute {
            // 2.4.33 · reserved before the result was written: paid once, live or as its mailbox row
            if (reserva != null) {
                entrega.pagarReserva(reserva, "combate") { ejecutar(it) }
                return@execute
            }
            // 2.4.31 · the entity of NOW (a traveller may have reconnected during the result pauses): give finds
            // the player by name, the capture must watch the same entity
            // 2.4.33 · and only one that can take the items (alive, connected, not in creative mode); otherwise the
            // commands go to the mailbox as they are configured, the claim fills {player}/{uuid} in.
            val actual = entrega.receptor(uuid)
            if (actual == null) {
                val nombre = antes?.name?.string ?: uuid.toString()
                val ok = try {
                    entrega.aplazarPremio(uuid, nombre, "combate", commands)
                } catch (e: Exception) {
                    com.gashi.cobbleranked.CobbleRankedMod.logger.error("[Rewards] end-of-battle prize of $nombre ($uuid) could not be queued: $commands", e)
                    false
                }
                if (ok) com.gashi.cobbleranked.CobbleRankedMod.logger.info("[Rewards] $nombre ($uuid) could not receive the end-of-battle prize: queued in the mailbox")
                return@execute
            }
            entrega.entregando(actual, "combate") { ejecutar(actual) }
        }
    }

    /**
     * Send Victory/Defeat title packets to both players
     */
    private fun sendVictoryDefeatTitles(winner: ServerPlayerEntity?, loser: ServerPlayerEntity?) {
        val fadePacket = TitleFadeS2CPacket(5, 60, 20) // 0.25s fadeIn, 3s stay, 1s fadeOut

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

    private fun broadcastMatchResult(winner: String, loser: String) {
        val message = LangService.getText("match_result_broadcast",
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
        change: Glicko2Service.RatingChange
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
            else -> formatStats.withLoss(change.newRating)
        }
        val newTier = newStats.tier
        formatStatsRepo.save(newStats)

        // Fire rank change event
        if (oldTier != newTier) {
            CobbleRankedEvents.RANK_CHANGED.invoker().onRankChanged(uuid, oldTier, newTier)
        }

        // Check and grant tier reward for ranked matches
        if (match.type == MatchType.RANKED) {
            checkAndGrantTierReward(uuid, formatStats, newStats, match)
        }
    }

    private fun teleportPlayersToExit(match: Match) {
        // Pre-compute arena world key for fallback teleport (use arena's world, not player's current world)
        val arenaWorldKey = RegistryKey.of(RegistryKeys.WORLD, match.arena.world)
        match.players.forEach { player ->
            getPlayer(player.uuid)?.let { serverPlayer ->
                // Try to restore to saved position, fallback to arena exit
                if (!PositionService.restore(serverPlayer)) {
                    val exitPos = match.arena.exitPos
                    val arenaWorld = ServiceLocator.server?.getWorld(arenaWorldKey)
                    ServiceLocator.server?.execute {
                        // Guarded: the restriction may not be cleared yet when we send them out.
                        com.gashi.cobbleranked.feature.restriction.TeleportGuard.allowing(player.uuid) {
                            serverPlayer.teleport(
                                arenaWorld,
                                exitPos.x, exitPos.y, exitPos.z, setOf(), exitPos.yaw, exitPos.pitch
                            )
                        }
                    }
                }
                // Clear position AFTER successful teleport (or fallback)
                PositionService.clear(player.uuid)
            }
        }
    }

    /**
     * Handle draw/cancel scenario where no clear winner exists (double KO, indeterminate HP).
     * Teleports players back and shows draw message. No ELO changes.
     */
    private suspend fun handleDraw(match: Match, reason: EndReason) {
        CobbleRankedMod.logger.info("[EndHandler] Match ${match.id} ended with no clear winner (reason: $reason)")

        // Stop battle music
        match.players.forEach { player ->
            getPlayer(player.uuid)?.let { MusicService.stopAll(it) }
        }

        // Show draw message
        match.players.forEach { player ->
            getPlayer(player.uuid)?.let { serverPlayer ->
                serverPlayer.sendMessage(LangService.getText("battle_result_draw_message"))
            }
        }

        // Add match cooldown (same as non-draw matches)
        match.players.forEach { player ->
            ServiceLocator.queueManager.addMatchCooldown(player.uuid, config.cooldowns.matchCooldownSeconds)
        }

        // Cross-server: save draw result to Redis
        val crossServerManager = ServiceLocator.crossServerManager
        val isCrossServerBattle = crossServerManager?.isEnabled == true && crossServerManager.isBattleServer()

        if (isCrossServerBattle) {
            match.players.forEach { player ->
                saveBattleResultToRedis(
                    player.uuid, false, 0,
                    0, 0, 0, 0, emptyList()
                )
            }
        }

        delay(3000)

        if (isCrossServerBattle) {
            val player1 = match.players[0]
            val player2 = match.players[1]
            val player1Server = crossServerManager?.getPlayerOriginServer(player1.uuid) ?: ""
            val player2Server = crossServerManager?.getPlayerOriginServer(player2.uuid) ?: ""
            crossServerManager?.publishMatchEnded(player1.uuid, player2.uuid, player1Server, player2Server)
            return
        }

        // Local mode: teleport back
        teleportPlayersToExit(match)
        delay(1000)
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(uuid)

    /**
     * Save battle result to Redis for cross-server display.
     * When player transfers back to origin server, they can see their result
     * and receive reward commands.
     */
    private fun saveBattleResultToRedis(
        playerUuid: UUID,
        isWinner: Boolean,
        eloChange: Int,
        opponentAlive: Int,
        myAlive: Int,
        opponentHp: Int,
        myHp: Int,
        rewardCommands: List<String>
    ) {
        val crossServerManager = ServiceLocator.crossServerManager ?: return
        val redisManager = crossServerManager.getRedisManager() ?: return

        try {
            val resultKey = "battle_result:$playerUuid"
            val resultData = mapOf(
                "isWinner" to isWinner,
                "eloChange" to eloChange,
                "opponentAlive" to opponentAlive,
                "myAlive" to myAlive,
                "opponentHp" to opponentHp,
                "myHp" to myHp,
                "rewardCommands" to rewardCommands,
                "timestamp" to System.currentTimeMillis()
            )

            redisManager.set(resultKey, Gson().toJson(resultData), 300) // 5 min TTL
            CobbleRankedMod.logger.info("[CrossServer] Saved battle result to Redis for $playerUuid")
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[CrossServer] Failed to save battle result to Redis: ${e.message}", e)
        }
    }

    /**
     * Record usage statistics for all Pokemon used in a ranked match.
     * Each team is saved as a separate record to ensure accurate teammate calculations.
     */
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

            // Save each team as a separate record for accurate teammate calculation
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

    /**
     * Extract a snapshot of a Pokemon's configuration for usage statistics.
     */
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

    /**
     * Extract held item display name.
     */
    private fun extractItemName(pokemon: Pokemon): String {
        val heldItem = pokemon.heldItem()
        if (heldItem.isEmpty) return "None"
        return heldItem.name.string
    }

    /**
     * Format species name including form if not "Normal" (e.g., "Charizard-Mega-X", "Rotom-Wash")
     */
    private fun formatSpeciesName(pokemon: Pokemon): String {
        val speciesName = pokemon.species.name
        val formName = pokemon.form.name
        return if (formName.equals("Normal", ignoreCase = true) || formName.isBlank()) {
            speciesName
        } else {
            "$speciesName-$formName"
        }
    }

    /**
     * Format EV spread as a human-readable string (e.g., "252 Atk / 4 Def / 252 Spe")
     */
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

    /**
     * Check and grant tier reward when player ranks up.
     * Only grants reward if tier increased and reward hasn't been claimed already.
     */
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

            // Only grant reward if tier increased
            if (newTier.ordinal <= oldTier.ordinal) return

            val rewardId = "rank_${newTier.name}_${seasonName}_$uuid"

            val rewardRepo = ServiceLocator.rewardRepository
            // Use wasDelivered (claimed=true) instead of isClaimed (row exists) so re-queuing
            // an unclaimed reward after a config change still works.
            if (rewardRepo.wasDelivered(uuid, rewardId)) return

            // 2.3.26 · Prize notice and sound only when the prize was really queued (a Pruebas rank-up queues nothing)
            if (!rewardManager.addRankReward(uuid, newTier.name, seasonName)) return

            // Notify player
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
