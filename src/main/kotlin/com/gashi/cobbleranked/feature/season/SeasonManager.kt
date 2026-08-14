package com.gashi.cobbleranked.feature.season

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.core.model.season.Season
import com.gashi.cobbleranked.core.repository.FormatStatsRepository
import com.gashi.cobbleranked.core.repository.SeasonRepository
import com.gashi.cobbleranked.core.service.Glicko2Service
import com.gashi.cobbleranked.feature.leaderboard.LeaderboardCache
import com.gashi.cobbleranked.feature.reward.RewardManager
import com.gashi.cobbleranked.infrastructure.config.PresetLoader
import com.gashi.cobbleranked.infrastructure.config.model.CrossServerConfig
import com.gashi.cobbleranked.infrastructure.config.model.ScheduledSeason
import com.gashi.cobbleranked.infrastructure.config.model.SeasonConfig
import com.gashi.cobbleranked.infrastructure.config.model.SeasonPreset
import com.gashi.cobbleranked.infrastructure.config.model.SeasonTransitionConfig
import com.gashi.cobbleranked.infrastructure.lang.LangService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import org.slf4j.LoggerFactory
import kotlinx.coroutines.delay
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

enum class SeasonState {
    ACTIVE,
    OFF_SEASON,
    PAUSED
}

class SeasonManager(
    private val seasonRepo: SeasonRepository,
    private val formatStatsRepo: FormatStatsRepository,
    private val config: SeasonConfig,
    private val crossServerConfig: CrossServerConfig,
    private val rewardManager: RewardManager?,
    private val scope: CoroutineScope,
    basePath: Path
) {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Season")
    private val archive = SeasonArchive(basePath.resolve("archives"))
    private val seasonTransitionLock = Mutex()

    private val isBattleServer: Boolean
        get() = !crossServerConfig.enabled || crossServerConfig.isBattleServer()

    var currentSeason: Season? = null
        private set

    var currentScheduledSeason: ScheduledSeason? = null
        private set

    var currentPreset: SeasonPreset = SeasonPreset.default()
        private set

    private fun applyPreset(presetName: String) {
        currentPreset = PresetLoader.load(presetName)
        scope.launch {
            runCatching { ServiceLocator.randbatsUpdateService?.ensureLoaded() }
                .onFailure { logger.warn("[Season] randbats ensureLoaded after preset swap failed: ${it.message}") }
        }
    }

    var state: SeasonState = SeasonState.OFF_SEASON
        private set

    private var lastEndedSeasonName: String? = null
    private var eloDecayJob: Job? = null

    suspend fun initialize() {
        val overlaps = config.findOverlappingSeasons()
        if (overlaps.isNotEmpty()) {
            overlaps.forEach { (a, b) ->
                logger.warn("Season overlap detected: '${a.name}' and '${b.name}' have overlapping dates.")
                broadcastToOps(LangService.getText(
                    "season_broadcast_overlap_warning",
                    "{season_a}" to a.name,
                    "{season_b}" to b.name
                ))
            }
        }

        val now = config.now()
        val zoneId = config.getZoneId()
        val activeScheduled = config.schedule.find { it.isActiveAt(now, zoneId) }

        if (activeScheduled != null) {
            var dbSeason = seasonRepo.findCurrent()

            if (dbSeason == null && !isBattleServer) {
                run {
                    repeat(5) { attempt ->
                        delay(2000)
                        dbSeason = seasonRepo.findCurrent()
                        if (dbSeason != null) {
                            logger.info("Found season on retry ${attempt + 1}")
                            return@run
                        }
                        logger.info("Retry ${attempt + 1}/5: No season in database yet...")
                    }
                }
            }

            if (dbSeason != null) {
                val season = dbSeason
                if (season.name != activeScheduled.name) {
                    logger.warn("Season mismatch detected: DB has '${season.name}' but schedule expects '${activeScheduled.name}'")
                    broadcastToOps(LangService.getText(
                        "season_broadcast_mismatch_warning",
                        "{db_season}" to season.name,
                        "{scheduled_season}" to activeScheduled.name
                    ))

                    if (isBattleServer) {
                        logger.info("Ending mismatched season '${season.name}' and starting '${activeScheduled.name}'")

                        if (config.archive.enabled) {
                            try {
                                val leaderboards = mutableMapOf<BattleFormat, List<FormatStats>>()
                                for (format in BattleFormat.enabledFormats()) {
                                    val limit = if (config.archive.keepAllPlayers) Int.MAX_VALUE else config.archive.topPlayersCount
                                    leaderboards[format] = formatStatsRepo.findTopByFormat(format, season.name, limit)
                                }
                                archive.archiveSeason(season, leaderboards, config.archive)
                            } catch (e: Exception) {
                                logger.error("Failed to archive mismatched season ${season.name}: ${e.message}", e)
                            }
                        }

                        try {
                            distributeSeasonRewardsQuietly(season.name)
                        } catch (e: Exception) {
                            logger.error("Failed to distribute rewards for mismatched season ${season.name}", e)
                        }

                        seasonRepo.markEnded(season.id)
                        lastEndedSeasonName = season.name

                        broadcastSeasonRotation(season.name, activeScheduled.name)

                        startSeason(activeScheduled)
                        return
                    }
                }

                // Load existing season from database (for cross-server sync).
                currentSeason = season
                currentScheduledSeason = activeScheduled
                applyPreset(activeScheduled.preset)
                state = SeasonState.ACTIVE
                logger.info("Loaded active season from database: ${season.name} (ID: ${season.id})")
                if (isBattleServer) {
                    try {
                        ensureCarryOverCompleted(season.name)
                    } catch (e: Exception) {
                        logger.error("Failed to ensure carryover for season ${season.name}: ${e.message}", e)
                    }
                }
            } else if (isBattleServer) {
                startSeason(activeScheduled)
            } else {
                state = SeasonState.OFF_SEASON
                logger.info("No active season in database yet after retries - will sync via checkSeasonRotation")
            }
        } else {
            if (isBattleServer) {
                val dbSeason = seasonRepo.findCurrent()
                if (dbSeason != null && dbSeason.isActive) {
                    logger.info("Found active DB season '${dbSeason.name}' with no active schedule - ending it now")
                    currentSeason = dbSeason
                    state = SeasonState.ACTIVE

                    val matchingScheduled = config.schedule.find { it.name == dbSeason.name }
                    currentScheduledSeason = matchingScheduled

                    endCurrentSeason()
                    return
                }
            }
            state = SeasonState.OFF_SEASON
            logger.info("No active season - entering off-season mode")
        }
    }

    private fun broadcastToOps(message: Text) {
        val server = ServiceLocator.server ?: return
        server.playerManager.playerList
            .filter { it.hasPermissionLevel(2) }
            .forEach { it.sendMessage(message) }
    }

    suspend fun checkSeasonRotation() {
        if (state == SeasonState.PAUSED) return

        if (!isBattleServer) {
            syncSeasonStateFromDb()
            return
        }

        // Lock prevents concurrent season transitions (e.g. admin command + scheduled tick).
        seasonTransitionLock.withLock {
            val now = config.now()
            val zoneId = config.getZoneId()
            val activeSeason = config.schedule.find { it.isActiveAt(now, zoneId) }

            val scheduled = currentScheduledSeason
            val activeSeasonObj = currentSeason
            val hasSeasonEnded = when {
                scheduled != null -> scheduled.hasEndedAt(now, zoneId)
                state == SeasonState.ACTIVE && activeSeasonObj != null -> {
                    val matchingScheduled = config.schedule.find { it.name == activeSeasonObj.name }
                    if (matchingScheduled != null) {
                        matchingScheduled.hasEndedAt(now, zoneId)
                    } else {
                        activeSeason == null
                    }
                }
                else -> false
            }

            when {
                state == SeasonState.OFF_SEASON && activeSeason != null -> {
                    startSeason(activeSeason)
                }
                state == SeasonState.ACTIVE && hasSeasonEnded -> {
                    val nextActiveSeason = config.schedule.find {
                        it.isActiveAt(now, zoneId) && it.name != currentScheduledSeason?.name
                    }
                    if (nextActiveSeason != null) {
                        transitionToSeason(nextActiveSeason)
                    } else {
                        endCurrentSeason()
                    }
                }
            }
        }
    }

    private suspend fun syncSeasonStateFromDb() {
        val now = config.now()
        val zoneId = config.getZoneId()
        val activeSeason = config.schedule.find { it.isActiveAt(now, zoneId) }

        if (activeSeason != null && state == SeasonState.OFF_SEASON) {
            val dbSeason = seasonRepo.findCurrent()
            if (dbSeason != null) {
                currentSeason = dbSeason
                currentScheduledSeason = activeSeason
                applyPreset(activeSeason.preset)
                state = SeasonState.ACTIVE
                logger.info("Synced active season from DB: ${dbSeason.name}")
            }
        } else if (activeSeason == null && state == SeasonState.ACTIVE) {
            LeaderboardCache.clear()
            state = SeasonState.OFF_SEASON
            currentSeason = null
            currentScheduledSeason = null
            logger.info("Synced off-season state from schedule")
        } else if (activeSeason != null && state == SeasonState.ACTIVE) {
            val dbSeason = seasonRepo.findCurrent()
            if (dbSeason != null && currentSeason?.name != dbSeason.name) {
                currentSeason = dbSeason
                currentScheduledSeason = activeSeason
                applyPreset(activeSeason.preset)
                LeaderboardCache.clear()
                logger.info("Synced season rotation from DB: ${dbSeason.name}")
            }
        }
    }

    private suspend fun startSeason(scheduled: ScheduledSeason) {
        logger.info("Starting season: ${scheduled.name}")

        val season = Season(
            id = 0,
            name = scheduled.name,
            startDate = scheduled.getStartDate(),
            endDate = scheduled.getEndDate(),
            isActive = true
        )
        val id = seasonRepo.create(season)
        currentSeason = season.copy(id = id)
        currentScheduledSeason = scheduled
        applyPreset(scheduled.preset)

        val previousSeasonName = lastEndedSeasonName ?: seasonRepo.findLastEnded()?.name

        try {
            ensureCarryOverCompleted(scheduled.name)
        } catch (e: Exception) {
            logger.error("Failed to carry over stats for season ${scheduled.name}: ${e.message}", e)
        }
        lastEndedSeasonName = null

        LeaderboardCache.clear()

        try {
            ServiceLocator.missionRepository.resetAllMilestones()
            logger.info("Reset all claimed milestones for new season")
        } catch (e: Exception) {
            logger.error("Failed to reset claimed milestones for new season: ${e.message}", e)
        }

        if (!config.onSeasonEnd.resetRankRewards && previousSeasonName != null) {
            try {
                carryOverClaimedRankRewards(previousSeasonName, scheduled.name)
            } catch (e: Exception) {
                logger.error("Failed to carry over rank reward claims: ${e.message}", e)
            }
        }

        state = SeasonState.ACTIVE
        logger.info("Season ${scheduled.name} started with preset: ${scheduled.preset}")
    }

    private suspend fun transitionToSeason(newScheduled: ScheduledSeason) {
        val oldSeason = currentSeason ?: return

        logger.info("Transitioning from season '${oldSeason.name}' to '${newScheduled.name}'")

        if (config.archive.enabled) {
            try {
                val leaderboards = mutableMapOf<BattleFormat, List<FormatStats>>()
                for (format in BattleFormat.enabledFormats()) {
                    val limit = if (config.archive.keepAllPlayers) Int.MAX_VALUE else config.archive.topPlayersCount
                    leaderboards[format] = formatStatsRepo.findTopByFormat(format, oldSeason.name, limit)
                }
                archive.archiveSeason(oldSeason, leaderboards, config.archive)
            } catch (e: Exception) {
                logger.error("Failed to archive season ${oldSeason.name}: ${e.message}", e)
            }
        }

        try {
            distributeSeasonRewardsQuietly(oldSeason.name)
        } catch (e: Exception) {
            logger.error("Failed to distribute rewards for season ${oldSeason.name}", e)
        }

        seasonRepo.markEnded(oldSeason.id)
        lastEndedSeasonName = oldSeason.name
        LeaderboardCache.clear()
        broadcastSeasonRotation(oldSeason.name, newScheduled.name)

        startSeason(newScheduled)

        notifySeasonTransition(oldSeason.name, newScheduled.name)
    }

    private suspend fun distributeSeasonRewardsQuietly(seasonName: String) {
        if (rewardManager == null) return

        var successCount = 0
        var failCount = 0
        val rewardLimit = if (config.archive.keepAllPlayers) Int.MAX_VALUE else config.archive.topPlayersCount
        for (format in BattleFormat.enabledFormats()) {
            val topPlayers = formatStatsRepo.findTopByFormat(format, seasonName, rewardLimit)
            topPlayers.forEachIndexed { index, stats ->
                val rank = index + 1
                try {
                    rewardManager.addSeasonReward(stats.uuid, format, rank, seasonName)
                    successCount++
                } catch (e: Exception) {
                    failCount++
                    logger.error("Failed to add season reward for ${stats.uuid} (format=$format, rank=$rank): ${e.message}")
                }
            }
        }
        logger.info("Distributed season rewards for season $seasonName ($successCount success, $failCount failed)")
    }

    private fun notifySeasonTransition(oldName: String, newName: String) {
        val server = ServiceLocator.server ?: return
        val transitionText = LangService.getText(
            "season_broadcast_transition",
            "{old_season}" to oldName,
            "{new_season}" to newName
        )

        server.playerManager.playerList.forEach { player ->
            player.sendMessage(transitionText)
        }
    }

    private suspend fun carryOverClaimedRankRewards(fromSeason: String, toSeason: String) {
        val rewardRepo = ServiceLocator.rewardRepository
        val previousStats = formatStatsRepo.findAllBySeason(fromSeason)
        logger.info("Found ${previousStats.size} players with stats in season $fromSeason")

        var carriedOverCount = 0
        for (playerStats in previousStats) {
            val claimedTiers = mutableListOf<String>()

            for (tier in RankTier.entries) {
                val oldRewardId = "rank_${tier.name}_${fromSeason}_${playerStats.uuid}"
                try {
                    if (rewardRepo.isClaimed(playerStats.uuid, oldRewardId)) {
                        claimedTiers.add(tier.name)
                    }
                } catch (e: Exception) {
                    logger.warn("Failed to check claim status for ${playerStats.uuid}: ${e.message}")
                }
            }

            if (claimedTiers.isEmpty()) continue

            for (tierName in claimedTiers) {
                val newRewardId = "rank_${tierName}_${toSeason}_${playerStats.uuid}"
                val oldRewardId = "rank_${tierName}_${fromSeason}_${playerStats.uuid}"
                try {
                    val oldRewards = rewardRepo.findPendingRewards(playerStats.uuid)
                    val oldReward = oldRewards.find { it.id == oldRewardId }

                    val newReward = com.gashi.cobbleranked.core.model.reward.PendingReward(
                        id = newRewardId,
                        uuid = playerStats.uuid,
                        seasonName = toSeason,
                        rewardType = "rank_$tierName",
                        commands = oldReward?.commands ?: emptyList(),
                        claimed = true
                    )
                    rewardRepo.addPendingReward(newReward)
                    carriedOverCount++
                } catch (e: Exception) {
                    logger.error("Failed to carry over rank reward claim for ${playerStats.uuid}: ${e.message}", e)
                }
            }
        }
        logger.info("Carried over rank reward claims for $carriedOverCount tiers from season $fromSeason to $toSeason")
    }

    private suspend fun ensureCarryOverCompleted(toSeasonName: String) {
        val previousSeasonName = lastEndedSeasonName ?: seasonRepo.findLastEnded()?.name ?: return
        val previousStats = formatStatsRepo.findAllBySeason(previousSeasonName)
        if (previousStats.isEmpty()) return
        val existingStats = formatStatsRepo.findAllBySeason(toSeasonName)
        if (existingStats.size < previousStats.size) {
            if (existingStats.isNotEmpty()) {
                logger.warn("Partial carryover detected (${existingStats.size}/${previousStats.size}) for $toSeasonName - re-running")
            }
            carryOverStats(previousSeasonName, toSeasonName, config.onSeasonEnd)
        } else {
            logger.info("Stats carryover already completed for season $toSeasonName (found ${existingStats.size} entries)")
        }
    }

    private suspend fun carryOverStats(fromSeasonName: String, toSeasonName: String, transition: SeasonTransitionConfig) {
        val previousStats = formatStatsRepo.findAllBySeason(fromSeasonName)
        if (previousStats.isEmpty()) {
            logger.info("No stats to carry over from season $fromSeasonName")
            return
        }

        var count = 0
        previousStats.forEach { old ->
            val newElo = when {
                transition.resetElo -> FormatStats.startingElo()
                transition.softResetElo -> {
                    val diff = old.elo - FormatStats.startingElo()
                    (FormatStats.startingElo() + (diff * transition.softResetFactor)).toInt()
                }
                else -> old.elo
            }

            val newStats = FormatStats(
                uuid = old.uuid,
                format = old.format,
                seasonName = toSeasonName,
                elo = newElo,
                highestElo = newElo,
                rd = if (transition.resetElo) Glicko2Service.defaultRD else old.rd,
                volatility = if (transition.resetElo) Glicko2Service.defaultVolatility else old.volatility,
                matches = 0,
                wins = 0,
                currentStreak = 0,
                bestStreak = 0,
                fleeCount = 0
            )
            formatStatsRepo.save(newStats)
            count++
        }
        logger.info("Carried over $count player stats from season $fromSeasonName to $toSeasonName")
    }

    private suspend fun endCurrentSeason() {
        val season = currentSeason ?: return

        logger.info("Ending season: ${season.name}")

        if (config.archive.enabled) {
            try {
                val leaderboards = mutableMapOf<BattleFormat, List<FormatStats>>()
                for (format in BattleFormat.enabledFormats()) {
                    val limit = if (config.archive.keepAllPlayers) Int.MAX_VALUE else config.archive.topPlayersCount
                    leaderboards[format] = formatStatsRepo.findTopByFormat(format, season.name, limit)
                }
                archive.archiveSeason(season, leaderboards, config.archive)
            } catch (e: Exception) {
                logger.error("Failed to archive season ${season.name}: ${e.message}", e)
            }
        }

        try {
            distributeSeasonRewards(season.name)
        } catch (e: Exception) {
            logger.error("Failed to distribute rewards for season ${season.name}", e)
        }

        seasonRepo.markEnded(season.id)
        lastEndedSeasonName = season.name
        LeaderboardCache.clear()
        broadcastSeasonRotation(season.name, null)

        state = SeasonState.OFF_SEASON
        currentSeason = null
        currentScheduledSeason = null

        logger.info("Season ended - entering off-season mode")

        scope.launch {
            com.gashi.cobbleranked.infrastructure.discord.DiscordWebhookService.sendSeasonEnd(
                season.name, "Leaderboard rewards distributed."
            )
        }
    }

    private suspend fun distributeSeasonRewards(seasonName: String) {
        if (rewardManager == null) return

        var successCount = 0
        var failCount = 0
        val rewardLimit = if (config.archive.keepAllPlayers) Int.MAX_VALUE else config.archive.topPlayersCount
        for (format in BattleFormat.enabledFormats()) {
            val topPlayers = formatStatsRepo.findTopByFormat(format, seasonName, rewardLimit)
            topPlayers.forEachIndexed { index, stats ->
                val rank = index + 1
                try {
                    rewardManager.addSeasonReward(stats.uuid, format, rank, seasonName)
                    successCount++
                } catch (e: Exception) {
                    failCount++
                    logger.error("Failed to add season reward for ${stats.uuid} (format=$format, rank=$rank): ${e.message}")
                }
            }
        }
        logger.info("Distributed season rewards for season $seasonName ($successCount success, $failCount failed)")

        notifyOnlinePlayersSeasonEnd()
    }

    private fun notifyOnlinePlayersSeasonEnd() {
        val server = ServiceLocator.server ?: return
        val seasonEndText = LangService.getText("season_broadcast_ended")

        server.playerManager.playerList.forEach { player ->
            player.sendMessage(seasonEndText)
        }
    }

    private fun broadcastSeasonRotation(oldSeasonName: String, newSeasonName: String?) {
        val crossServerManager = ServiceLocator.crossServerManager ?: return
        if (!crossServerManager.isEnabled) return
        val redisManager = crossServerManager.getRedisManager() ?: return

        val payload = com.google.gson.JsonObject().apply {
            addProperty("oldSeasonName", oldSeasonName)
            addProperty("newSeasonName", newSeasonName ?: "Off-Season")
        }

        val message = com.gashi.cobbleranked.integration.crossserver.RedisMessage(
            type = com.gashi.cobbleranked.integration.crossserver.RedisMessageType.SEASON_ROTATED,
            payload = payload
        )

        redisManager.publishSeason(message)
        logger.info("Broadcast season rotation to lobby servers: $oldSeasonName -> ${newSeasonName ?: "Off-Season"}")
    }

    fun isOffSeason(): Boolean {
        val now = config.now()
        val zoneId = config.getZoneId()
        val hasActiveSchedule = config.schedule.any { it.isActiveAt(now, zoneId) }
        return !hasActiveSchedule || currentSeason == null
    }

    fun isPaused(): Boolean = state == SeasonState.PAUSED

    fun isRankedEnabled(): Boolean = state == SeasonState.ACTIVE || state == SeasonState.PAUSED

    fun pauseSeason(): Boolean {
        if (state != SeasonState.ACTIVE) return false
        state = SeasonState.PAUSED
        logger.info("Season paused by admin")
        notifyPlayersPause(true)
        ServiceLocator.crossServerManager?.publishSeasonPaused()
        return true
    }

    fun resumeSeason(): Boolean {
        if (state != SeasonState.PAUSED) return false
        state = SeasonState.ACTIVE
        logger.info("Season resumed by admin")
        notifyPlayersPause(false)
        ServiceLocator.crossServerManager?.publishSeasonResumed()
        return true
    }

    private fun notifyPlayersPause(paused: Boolean) {
        val server = ServiceLocator.server ?: return
        val key = if (paused) "season_paused_message" else "season_resumed_message"
        val text = LangService.getText(key)
        server.playerManager.playerList.forEach { it.sendMessage(text) }
    }

    fun setStatePaused() {
        if (state != SeasonState.ACTIVE) return
        state = SeasonState.PAUSED
    }

    fun setStateResumed() {
        if (state != SeasonState.PAUSED) return
        state = SeasonState.ACTIVE
    }

    suspend fun trySyncIfOffSeason(): Boolean {
        if (state != SeasonState.OFF_SEASON) return true
        if (isBattleServer) return false

        val now = config.now()
        val zoneId = config.getZoneId()
        val activeSeason = config.schedule.find { it.isActiveAt(now, zoneId) } ?: return false

        val dbSeason = seasonRepo.findCurrent()
        if (dbSeason != null) {
            currentSeason = dbSeason
            currentScheduledSeason = activeSeason
            applyPreset(activeSeason.preset)
            state = SeasonState.ACTIVE
            logger.info("Quick sync successful: ${dbSeason.name}")
            return true
        }
        return false
    }

    fun getSeasonArchive(): SeasonArchive = archive

    fun getTimezone(): String = config.timezone

    fun getRemainingDays(): Int {
        val scheduled = currentScheduledSeason ?: return 0
        val now = config.now()
        val zoneId = config.getZoneId()
        return ChronoUnit.DAYS.between(now, scheduled.getEndDateTime(zoneId)).toInt().coerceAtLeast(0)
    }

    fun getRemainingTimeFormatted(): String {
        val scheduled = currentScheduledSeason ?: return "0d 0h"
        val now = config.now()
        val zoneId = config.getZoneId()
        val endDateTime = scheduled.getEndDateTime(zoneId)
        val totalSeconds = ChronoUnit.SECONDS.between(now, endDateTime).coerceAtLeast(0)

        val days = totalSeconds / 86400
        val hours = (totalSeconds % 86400) / 3600
        val minutes = (totalSeconds % 3600) / 60

        return when {
            days > 0 -> "${days}d ${hours}h"
            hours > 0 -> "${hours}h ${minutes}m"
            else -> "${minutes}m"
        }
    }

    fun getNextSeasonInfo(): ScheduledSeason? {
        val now = config.now()
        val zoneId = config.getZoneId()
        return config.schedule
            .filter { it.hasNotStartedAt(now, zoneId) }
            .minByOrNull { it.getStartDateTime(zoneId) }
    }

    fun startEloDecayTask() {
        eloDecayJob?.cancel()
        val decayConfig = ServiceLocator.config.elo.eloDecay
        if (!decayConfig.enabled) return

        logger.info("[Season] Starting ELO decay task (interval=${decayConfig.checkIntervalHours}h, threshold=${decayConfig.thresholdDays}d, minElo=${decayConfig.minimumElo})")
        eloDecayJob = scope.launch {
            while (true) {
                delay(decayConfig.checkIntervalHours.toLong() * 60 * 60 * 1000)
                runEloDecay(decayConfig)
            }
        }
    }

    private suspend fun runEloDecay(decayConfig: com.gashi.cobbleranked.infrastructure.config.model.EloDecayConfig) {
        val seasonName = currentSeason?.name ?: return
        if (state != SeasonState.ACTIVE) return

        // Cross-server: acquire a Redis lock so only one server runs the decay per interval.
        val crossServer = ServiceLocator.crossServerManager
        val redis = crossServer?.getRedisManager()
        val lockKey = "cobbleranked:elo_decay_lock"
        val serverId = crossServer?.serverId ?: "single"

        val hasLock = if (crossServer?.isEnabled == true && redis != null) {
            val ttlSeconds = decayConfig.checkIntervalHours * 1800
            redis.tryAcquireLock(lockKey, serverId, ttlSeconds)
        } else true

        if (!hasLock) {
            logger.debug("[Season] ELO decay skipped - another server holds the lock")
            return
        }

        try {
            val thresholdMs = decayConfig.thresholdDays.toLong() * 86_400_000L
            val results = formatStatsRepo.decayInactiveElo(
                seasonName = seasonName,
                thresholdMs = thresholdMs,
                minimumElo = decayConfig.minimumElo,
                decayPerDay = decayConfig.decayPerDay,
                floorElo = ServiceLocator.config.elo.floorElo
            )

            if (results.isNotEmpty()) {
                LeaderboardCache.clear()
                logger.info("[Season] ELO decay: ${results.size} players decayed in season $seasonName")

                val server = ServiceLocator.server ?: return
                for (entry in results) {
                    val player = server.playerManager.getPlayer(entry.uuid) ?: continue
                    player.sendMessage(
                        LangService.getText(
                            "elo_decay_notification",
                            "{elo_lost}" to (entry.eloBefore - entry.eloAfter).toString(),
                            "{elo_current}" to entry.eloAfter.toString()
                        )
                    )
                }
            }
        } catch (e: Exception) {
            logger.error("[Season] ELO decay failed: ${e.message}", e)
        } finally {
            if (crossServer?.isEnabled == true && redis != null) {
                redis.releaseLock(lockKey, serverId)
            }
        }
    }

    fun shutdown() {
        eloDecayJob?.cancel()
    }
}
