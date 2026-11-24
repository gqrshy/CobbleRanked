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
    private val seasonAuthority: Boolean = true,
    private val scope: CoroutineScope,
    basePath: Path
) {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Season")
    private val archive = SeasonArchive(basePath.resolve("archives"))
    private val seasonTransitionLock = Mutex()

    // Only the season authority manages rotation: in cross-server mode the battle server, and never
    // a server with seasonAuthority=false (test servers on the shared DB just follow the DB).
    private val isBattleServer: Boolean
        get() = seasonAuthority && (!crossServerConfig.enabled || crossServerConfig.isBattleServer())

    /** Same authority check as season rotation (anti win-trading payouts reuse it). */
    val isSeasonAuthority: Boolean get() = isBattleServer

    var currentSeason: Season? = null
        private set

    var currentScheduledSeason: ScheduledSeason? = null
        private set

    var currentPreset: SeasonPreset = SeasonPreset.default()
        private set

    var state: SeasonState = SeasonState.OFF_SEASON
        private set

    private var lastEndedSeasonName: String? = null
    private var eloDecayJob: Job? = null

    suspend fun initialize() {
        logger.info("[Season] Season authority on this server: $isBattleServer (seasonAuthority=$seasonAuthority)")
        // Check for overlapping seasons and warn operators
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
            // Check if there's already an active season in the database
            var dbSeason = seasonRepo.findCurrent()

            // For lobby servers: retry a few times if no season found (battle server may still be creating it)
            if (dbSeason == null && !isBattleServer) {
                repeat(5) { attempt ->
                    delay(2000) // Wait 2 seconds between retries
                    dbSeason = seasonRepo.findCurrent()
                    if (dbSeason != null) {
                        logger.info("Found season on retry ${attempt + 1}")
                        return@repeat
                    }
                    logger.info("Retry ${attempt + 1}/5: No season in database yet...")
                }
            }

            if (dbSeason != null) {
                val season = dbSeason
                // Check if DB season name matches scheduled season name
                if (season.name != activeScheduled.name) {
                    logger.warn("Season mismatch detected: DB has '${season.name}' but schedule expects '${activeScheduled.name}'")
                    broadcastToOps(LangService.getText(
                        "season_broadcast_mismatch_warning",
                        "{db_season}" to season.name,
                        "{scheduled_season}" to activeScheduled.name
                    ))

                    if (isBattleServer) {
                        // Battle server: End mismatched DB season and start scheduled one
                        // Treat like a normal season transition - archive and distribute rewards first
                        logger.info("Ending mismatched season '${season.name}' and starting '${activeScheduled.name}'")

                        // Single-runner guard (shared DB CAS): only one instance distributes.
                        if (seasonRepo.markEndedIfActiveByName(season.name)) {
                            // 1. Archive leaderboards for old season
                            if (config.archive.enabled) {
                                val leaderboards = mutableMapOf<BattleFormat, List<FormatStats>>()
                                for (format in BattleFormat.entries.filter { !it.isRandomBattle }) {
                                    val limit = if (config.archive.keepAllPlayers) Int.MAX_VALUE else config.archive.topPlayersCount
                                    leaderboards[format] = formatStatsRepo.findTopByFormat(format, season.name, limit)
                                }
                                archive.archiveSeason(season, leaderboards, config.archive)
                            }

                            // 2. Distribute rewards for old season
                            try {
                                distributeSeasonRewardsQuietly(season.name)
                            } catch (e: Exception) {
                                logger.error("Failed to distribute rewards for mismatched season ${season.name}", e)
                            }

                            // 3. Broadcast to lobby servers via Redis
                            broadcastSeasonRotation(season.name, activeScheduled.name)
                        } else {
                            logger.info("Mismatched season '${season.name}' end already handled by another instance — skipping distribution")
                        }
                        lastEndedSeasonName = season.name

                        // 4. Start new season
                        startSeason(activeScheduled)
                        return
                    }
                }

                // Load existing season from database (for cross-server sync)
                currentSeason = season
                currentScheduledSeason = activeScheduled
                currentPreset = PresetLoader.load(activeScheduled.preset)
                state = SeasonState.ACTIVE
                logger.info("Loaded active season from database: ${season.name} (ID: ${season.id})")
            } else if (isBattleServer) {
                // Only battle server creates new seasons
                startSeason(activeScheduled)
            } else {
                // Lobby server: no season in DB yet after retries, will sync later via checkSeasonRotation
                state = SeasonState.OFF_SEASON
                logger.info("No active season in database yet after retries - will sync via checkSeasonRotation")
            }
        } else {
            // No active scheduled season - check if DB has a season that needs to be ended
            if (isBattleServer) {
                val dbSeason = seasonRepo.findCurrent()
                if (dbSeason != null && dbSeason.isActive) {
                    // DB has active season but no scheduled season is active
                    // This means the season ended while server was down - distribute rewards now
                    logger.info("Found active DB season '${dbSeason.name}' with no active schedule - ending it now")
                    currentSeason = dbSeason
                    state = SeasonState.ACTIVE  // Temporarily set to allow endCurrentSeason to work

                    // Find matching scheduled season for archive/reward purposes
                    val matchingScheduled = config.schedule.find { it.name == dbSeason.name }
                    currentScheduledSeason = matchingScheduled

                    // End the season (this will distribute rewards)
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
        // Skip rotation checks while paused
        if (state == SeasonState.PAUSED) return

        // In cross-server mode, only battle server performs rotation checks
        if (!isBattleServer) {
            // Lobby servers sync state from DB instead
            syncSeasonStateFromDb()
            return
        }

        // Lock to prevent concurrent season transitions (e.g., admin command + scheduled tick)
        seasonTransitionLock.withLock {
            val now = config.now()
            val zoneId = config.getZoneId()
            val activeSeason = config.schedule.find { it.isActiveAt(now, zoneId) }

            // Determine if current season has ended
            // Primary check: use currentScheduledSeason if available
            // Fallback: if no active scheduled season exists but state is ACTIVE, season has ended
            val scheduled = currentScheduledSeason
            val activeSeasonObj = currentSeason
            val hasSeasonEnded = when {
                scheduled != null -> scheduled.hasEndedAt(now, zoneId)
                state == SeasonState.ACTIVE && activeSeasonObj != null -> {
                    // Fallback: find matching scheduled season by name from DB season
                    val matchingScheduled = config.schedule.find { it.name == activeSeasonObj.name }
                    if (matchingScheduled != null) {
                        matchingScheduled.hasEndedAt(now, zoneId)
                    } else {
                        // No matching schedule found - check if any active season exists
                        // If none exists, current season should end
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
                    // Check if there's another active season to transition to (overlapping seasons)
                    val nextActiveSeason = config.schedule.find {
                        it.isActiveAt(now, zoneId) && it.name != currentScheduledSeason?.name
                    }
                    if (nextActiveSeason != null) {
                        // Transition to overlapping season without "season ended" notification
                        transitionToSeason(nextActiveSeason)
                    } else {
                        // No other active season - truly end the season
                        endCurrentSeason()
                    }
                }
            }
        }
    }

    /**
     * Sync season state from database (for lobby servers in cross-server mode)
     */
    private suspend fun syncSeasonStateFromDb() {
        // Followers take the season from the shared DB, not from their own calendar: the authority
        // decides when a season starts or ends. A different active season in the DB (back-to-back
        // seasons) is adopted at once; no active season in the DB means off-season.
        if (!seasonAuthority) {
            val dbSeason = seasonRepo.findCurrent()
            if (dbSeason != null && dbSeason.name != currentSeason?.name) {
                val scheduled = config.schedule.find { it.name == dbSeason.name }
                LeaderboardCache.clear()
                currentSeason = dbSeason
                currentScheduledSeason = scheduled
                if (scheduled != null) currentPreset = PresetLoader.load(scheduled.preset)
                state = SeasonState.ACTIVE
                logger.info("Synced active season from DB (follower): ${dbSeason.name}")
            } else if (dbSeason == null && state == SeasonState.ACTIVE) {
                LeaderboardCache.clear()
                state = SeasonState.OFF_SEASON
                currentSeason = null
                currentScheduledSeason = null
                logger.info("Synced off-season state from DB (follower)")
                LeaderboardCache.preloadArchives()
            }
            return
        }

        val now = config.now()
        val zoneId = config.getZoneId()
        val activeSeason = config.schedule.find { it.isActiveAt(now, zoneId) }

        if (activeSeason != null && state == SeasonState.OFF_SEASON) {
            // Season started - load from DB
            val dbSeason = seasonRepo.findCurrent()
            if (dbSeason != null) {
                currentSeason = dbSeason
                currentScheduledSeason = activeSeason
                currentPreset = PresetLoader.load(activeSeason.preset)
                state = SeasonState.ACTIVE
                logger.info("Synced active season from DB: ${dbSeason.name}")
            }
        } else if (activeSeason == null && state == SeasonState.ACTIVE) {
            // Season ended
            LeaderboardCache.clear()
            state = SeasonState.OFF_SEASON
            currentSeason = null
            currentScheduledSeason = null
            logger.info("Synced off-season state from schedule")
            LeaderboardCache.preloadArchives()
        }
    }

    private suspend fun startSeason(scheduled: ScheduledSeason) {
        logger.info("Starting season: ${scheduled.name}")

        // Adopt an already-active season with this name if another instance (sharing the DB) created
        // it first, instead of inserting a duplicate season row. Reduces duplicate-season rows when
        // multiple ranked instances rotate at the same time against one MySQL.
        val existing = seasonRepo.findCurrent()
        val season: Season = if (existing != null && existing.isActive && existing.name == scheduled.name) {
            logger.info("Adopting existing active season '${scheduled.name}' (id=${existing.id}) created by another instance")
            existing
        } else {
            val created = Season(
                id = 0,
                name = scheduled.name,
                startDate = scheduled.getStartDate(),
                endDate = scheduled.getEndDate(),
                isActive = true
            )
            created.copy(id = seasonRepo.create(created))
        }
        currentSeason = season
        currentScheduledSeason = scheduled
        currentPreset = PresetLoader.load(scheduled.preset)

        // Carry over stats from previous season BEFORE marking active
        // Use in-memory tracking first, fallback to database for crash recovery
        val previousSeasonName = lastEndedSeasonName ?: seasonRepo.findLastEnded()?.name
        if (previousSeasonName != null) {
            // Check if carryover already happened (prevents double carryover on restart)
            // Compare counts to detect partial carryover (e.g., crash during carryover)
            val previousStats = formatStatsRepo.findAllBySeason(previousSeasonName)
            val existingStats = formatStatsRepo.findAllBySeason(scheduled.name)
            if (existingStats.size < previousStats.size) {
                // Partial or no carryover - run/re-run (UPSERT is idempotent)
                if (existingStats.isNotEmpty()) {
                    logger.warn("Partial carryover detected (${existingStats.size}/${previousStats.size}) - re-running")
                }
                carryOverStats(previousSeasonName, scheduled.name, config.onSeasonEnd)
            } else {
                logger.info("Stats carryover already completed for season ${scheduled.name} (found ${existingStats.size} entries)")
            }
            lastEndedSeasonName = null
        }

        // Clear any stale leaderboard/archive cache from previous season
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

        // Only mark active after carryover is complete
        state = SeasonState.ACTIVE
        logger.info("Season ${scheduled.name} started with preset: ${scheduled.preset}")
    }

    /**
     * Transition from current season to a new overlapping season.
     * Unlike endCurrentSeason(), this does NOT notify players with "Season ended!" message.
     * Instead, it notifies about the new season starting.
     */
    private suspend fun transitionToSeason(newScheduled: ScheduledSeason) {
        val oldSeason = currentSeason ?: return

        logger.info("Transitioning from season '${oldSeason.name}' to '${newScheduled.name}'")

        // Single-runner guard (shared DB CAS): only the instance that flips the old season inactive
        // archives + distributes its rewards. Others skip straight to adopting the new season.
        val isEnder = seasonRepo.markEndedIfActiveByName(oldSeason.name)
        if (isEnder) {
            // 1. Archive leaderboards for old season
            if (config.archive.enabled) {
                val leaderboards = mutableMapOf<BattleFormat, List<FormatStats>>()
                for (format in BattleFormat.entries.filter { !it.isRandomBattle }) {
                    val limit = if (config.archive.keepAllPlayers) Int.MAX_VALUE else config.archive.topPlayersCount
                    leaderboards[format] = formatStatsRepo.findTopByFormat(format, oldSeason.name, limit)
                }
                archive.archiveSeason(oldSeason, leaderboards, config.archive)
            }

            // 2. Distribute rewards for old season
            try {
                distributeSeasonRewardsQuietly(oldSeason.name)
            } catch (e: Exception) {
                logger.error("Failed to distribute rewards for season ${oldSeason.name}", e)
            }

            // 3. Broadcast to lobby servers via Redis
            broadcastSeasonRotation(oldSeason.name, newScheduled.name)
        } else {
            logger.info("Transition end of '${oldSeason.name}' already handled by another instance — skipping distribution")
        }

        // 4. Track for stats carryover
        lastEndedSeasonName = oldSeason.name

        // 5. Clear leaderboard cache
        LeaderboardCache.clear()

        // 6. Start new season (stats carryover happens here)
        startSeason(newScheduled)

        // 7. Notify players about the transition
        notifySeasonTransition(oldSeason.name, newScheduled.name)
    }

    /**
     * Number of top players per format that season-end rewards must cover. Derived from the highest
     * configured season-reward rank (NOT the archive top-N), so shrinking archive size can never
     * silently stop paying ranks that still have rewards defined. Falls back to the archive limit
     * only when no season rewards are configured at all.
     */
    private fun rewardRankLimit(): Int {
        val maxRewardRank = ServiceLocator.config.rewards.seasonRewards.values
            .flatten()
            .maxOfOrNull { it.getMaxRank() }
        return maxRewardRank
            ?: if (config.archive.keepAllPlayers) Int.MAX_VALUE else config.archive.topPlayersCount
    }

    /**
     * Leaderboard used for every season-reward path (distribute, redistribute, verify): only players
     * who meet the minimum matches / wins / different opponents of rewards.yaml, ranked among themselves.
     */
    private suspend fun eligibleTop(
        format: BattleFormat,
        seasonName: String,
        limit: Int,
        recordRetentions: Boolean = false
    ): List<FormatStats> {
        val r = ServiceLocator.config.rewards
        // Anti win-trading: players with too many voided matches this season lose the season reward
        // and the places below move up. A DB error here propagates so the format is retried later
        // instead of paying a win-trader.
        val retained = com.gashi.cobbleranked.feature.battle.WinTradeGuard.retainedPlayers(seasonName, forPayout = recordRetentions, seasonAuthority = isBattleServer)
        val fetchLimit = if (retained.isEmpty() || limit == Int.MAX_VALUE) limit else limit + retained.size
        val raw = formatStatsRepo.findTopEligibleByFormat(
            format, seasonName, fetchLimit,
            r.seasonRewardMinMatches, r.seasonRewardMinWins, r.seasonRewardMinOpponents
        )
        if (retained.isEmpty()) return raw
        val kept = mutableListOf<FormatStats>()
        raw.forEachIndexed { index, stats ->
            val flags = retained[stats.uuid]
            if (flags != null) {
                // Only a place that really had a prize (same rule as addSeasonReward) gets a
                // "you lost your reward" notice.
                if (recordRetentions && index < limit && rewardManager?.hasSeasonReward(format, index + 1) == true) {
                    com.gashi.cobbleranked.feature.battle.WinTradeGuard.recordRetention(seasonName, stats.uuid, format, index + 1, flags)
                }
            } else if (kept.size < limit) {
                kept += stats
            }
        }
        return kept
    }

    /**
     * Distribute rewards without the "Season ended" notification.
     */
    private suspend fun distributeSeasonRewardsQuietly(seasonName: String) {
        if (rewardManager == null) return

        var successCount = 0
        var failCount = 0
        val rewardLimit = rewardRankLimit()
        for (format in BattleFormat.entries.filter { !it.isRandomBattle }) {
            try {
                val topPlayers = eligibleTop(format, seasonName, rewardLimit, recordRetentions = true)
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
            } catch (e: Exception) {
                failCount++
                logger.error("Failed to load/distribute format $format for season $seasonName — skipping this format", e)
            }
        }
        if (failCount > 0) {
            logger.warn("Distributed season rewards for season $seasonName ($successCount success, $failCount FAILED). Run '/rankedadmin season redistribute $seasonName' to retry.")
        } else {
            logger.info("Distributed season rewards for season $seasonName ($successCount success, 0 failed)")
        }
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

    /**
     * Carry over claimed rank rewards from one season to the next.
     * When a player had a claimed rank reward in the old season, create a corresponding
     * claimed reward in the new season so they don't lose their claim history.
     */
    private suspend fun carryOverClaimedRankRewards(fromSeason: String, toSeason: String) {
        val rewardRepo = ServiceLocator.rewardRepository
        val previousStats = formatStatsRepo.findAllBySeason(fromSeason)
        logger.info("Found ${previousStats.size} players with stats in season $fromSeason")

        var carriedOverCount = 0
        for (playerStats in previousStats) {
            val claimedTiers = mutableListOf<String>()

            // Check each rank tier for claimed rewards in old season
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

            // Create claimed rewards in new season for each previously claimed tier
            for (tierName in claimedTiers) {
                val newRewardId = "rank_${tierName}_${toSeason}_${playerStats.uuid}"
                val oldRewardId = "rank_${tierName}_${fromSeason}_${playerStats.uuid}"
                try {
                    // Look up old reward commands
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

    private suspend fun carryOverStats(fromSeasonName: String, toSeasonName: String, transition: SeasonTransitionConfig) {
        val previousStats = formatStatsRepo.findAllBySeason(fromSeasonName)
        if (previousStats.isEmpty()) {
            logger.info("No stats to carry over from season $fromSeasonName")
            return
        }

        var count = 0
        previousStats.forEach { old ->
            val newElo = when {
                transition.resetElo -> FormatStats.DEFAULT_ELO
                transition.softResetElo -> {
                    val diff = old.elo - FormatStats.DEFAULT_ELO
                    (FormatStats.DEFAULT_ELO + (diff * transition.softResetFactor)).toInt()
                }
                else -> old.elo
            }

            val newStats = FormatStats(
                uuid = old.uuid,
                format = old.format,
                seasonName = toSeasonName,
                elo = newElo,
                rd = if (transition.resetElo) Glicko2Service.defaultRD else old.rd,
                volatility = if (transition.resetElo) Glicko2Service.defaultVolatility else old.volatility,
                matches = if (transition.resetWinLoss) 0 else old.matches,
                wins = if (transition.resetWinLoss) 0 else old.wins,
                currentStreak = if (transition.resetStreak) 0 else old.currentStreak,
                bestStreak = if (transition.resetStreak) 0 else old.bestStreak,
                fleeCount = 0  // Always reset flee count on new season (penalty resets)
            )
            formatStatsRepo.save(newStats)
            count++
        }
        logger.info("Carried over $count player stats from season $fromSeasonName to $toSeasonName")
    }

    private suspend fun endCurrentSeason() {
        val season = currentSeason ?: return

        logger.info("Ending season: ${season.name}")

        // Single-runner guard via the shared DB (no Redis required): only ONE instance flips
        // is_active TRUE->FALSE and therefore archives + distributes the season's rewards. Other
        // instances sharing the same database skip the (otherwise duplicated) distribution and just
        // move their own local state to off-season. This is what makes season-end safe when N ranked
        // instances point at one MySQL without a designated battle server.
        val isEnder = seasonRepo.markEndedIfActiveByName(season.name)
        if (isEnder) {
            // 1. Archive leaderboards
            if (config.archive.enabled) {
                val leaderboards = mutableMapOf<BattleFormat, List<FormatStats>>()
                for (format in BattleFormat.entries.filter { !it.isRandomBattle }) {
                    val limit = if (config.archive.keepAllPlayers) Int.MAX_VALUE else config.archive.topPlayersCount
                    leaderboards[format] = formatStatsRepo.findTopByFormat(format, season.name, limit)
                }
                archive.archiveSeason(season, leaderboards, config.archive)
            }

            // 2. Distribute rewards synchronously (prevents data loss on server shutdown)
            val fallos = try {
                distributeSeasonRewards(season.name)
            } catch (e: Exception) {
                logger.error("Failed to distribute rewards for season ${season.name}", e)
                1
            }

            // Settled: stop any later boot's reconciliation from recomputing this season's ranks
            // (which is how a rank drift across a bracket boundary handed out a second prize).
            // With failures it stays open so the next boot's reconciliation queues what is missing.
            if (fallos == 0) {
                try {
                    seasonRepo.markRewardsDistributed(season.name)
                } catch (e: Exception) {
                    logger.warn("Could not mark rewards_distributed for ${season.name}: ${e.message}")
                }
            } else {
                logger.warn("Season ${season.name} NOT marked as distributed ($fallos failed); the next boot reconciles it")
            }

            // 3. Broadcast to lobby servers via Redis (no-op when cross-server disabled)
            broadcastSeasonRotation(season.name, null)
            logger.info("This instance distributed season-end rewards for ${season.name}")
        } else {
            logger.info("Season ${season.name} end already claimed by another instance — skipping archive/distribution")
        }

        // Every instance: track carryover, clear cache, notify its own online players, go off-season.
        lastEndedSeasonName = season.name
        LeaderboardCache.clear()
        notifyOnlinePlayersSeasonEnd()
        state = SeasonState.OFF_SEASON
        currentSeason = null
        currentScheduledSeason = null

        logger.info("Season ended - entering off-season mode")
        // Show the season that just ended in the top right away (read from the shared DB, so
        // every instance gets it, not only the one that wrote the local archive file).
        LeaderboardCache.preloadArchives()
    }

    /**
     * Public entry-point so admins can re-run distribution from `/rankedadmin season redistribute`.
     * Internally identical to the private version called during normal season-end.
     */
    suspend fun redistributeSeasonRewards(seasonName: String): Pair<Int, Int> {
        if (rewardManager == null) return 0 to 0
        var success = 0
        var fail = 0
        val rewardLimit = rewardRankLimit()
        for (format in BattleFormat.entries.filter { !it.isRandomBattle }) {
            try {
                val topPlayers = eligibleTop(format, seasonName, rewardLimit, recordRetentions = true)
                topPlayers.forEachIndexed { index, stats ->
                    val rank = index + 1
                    try {
                        rewardManager!!.addSeasonReward(stats.uuid, format, rank, seasonName)
                        success++
                    } catch (e: Exception) {
                        fail++
                        logger.error("Redistribute: Failed to add season reward for ${stats.uuid} (format=$format, rank=$rank): ${e.message}")
                    }
                }
            } catch (e: Exception) {
                fail++
                logger.error("Redistribute: Failed to load/distribute format $format for season $seasonName — skipping this format", e)
            }
        }
        logger.info("Redistribute season $seasonName complete ($success success, $fail failed)")
        return success to fail
    }

    /**
     * Count how many season rewards were already delivered (claimed) for a given season.
     * Used by `/rankedadmin season verify`.
     */
    suspend fun countDeliveredSeasonRewards(seasonName: String): Triple<Int, Int, Int> {
        val rewardRepo = ServiceLocator.rewardRepository
        var totalEligible = 0
        var queued = 0
        var claimed = 0
        // Same reward-derived limit as distribution so `/season verify` counts the exact eligible set.
        val rewardLimit = rewardRankLimit()
        for (format in BattleFormat.entries.filter { !it.isRandomBattle }) {
            val topPlayers = eligibleTop(format, seasonName, rewardLimit)
            topPlayers.forEachIndexed { index, stats ->
                val rank = index + 1
                val formatRewards = ServiceLocator.config.rewards.seasonRewards[format.name] ?: return@forEachIndexed
                val rewardData = formatRewards.find { it.appliesTo(rank) } ?: return@forEachIndexed
                if (!rewardData.hasRewards()) return@forEachIndexed
                totalEligible++
                val rewardId = "season_${format.name}_${rewardData.id}_${seasonName}_${stats.uuid}"
                if (rewardRepo.wasDelivered(stats.uuid, rewardId)) {
                    claimed++
                } else if (rewardRepo.isClaimed(stats.uuid, rewardId)) {
                    // row exists with claimed=false → queued but not yet claimed
                    queued++
                }
            }
        }
        return Triple(totalEligible, queued, claimed)
    }

    /**
     * Startup self-heal for the crash-during-distribution case. If the most-recently-ended season
     * has fewer queued+claimed reward rows than eligible players (because the distributing instance
     * was killed part-way, or a transient DB error skipped a format), re-run distribution ONCE.
     * Safe to call on every boot: addSeasonReward is idempotent (wasDelivered dedupe +
     * upsert-preserving-claimed), so already-delivered rewards are never touched or duplicated.
     */
    suspend fun reconcileLastEndedSeasonRewards() {
        if (rewardManager == null) return
        val lastEnded = try {
            seasonRepo.findLastEnded() ?: return
        } catch (e: Exception) {
            logger.warn("[Reconcile] Could not query last-ended season: ${e.message}")
            return
        }

        // Once a season's rewards are marked distributed, NEVER recompute them again. findLastEnded
        // is sticky (it keeps returning the same season until a newer one ends), so without this the
        // reconciliation re-derived ranks from a LIVE leaderboard on every single boot — and any
        // rank drift across a bracket boundary minted a second prize.
        try {
            if (seasonRepo.areRewardsDistributed(lastEnded.name)) {
                logger.info("[Reconcile] Season '${lastEnded.name}' already marked as distributed — nothing to do")
                return
            }
        } catch (e: Exception) {
            logger.warn("[Reconcile] Could not read rewards_distributed for '${lastEnded.name}', skipping reconcile to stay safe: ${e.message}")
            return
        }
        // Anti win-trading: freeze the retention list FIRST, so the count below and any
        // redistribution use the same list. Not allowed here (not the production authority) or
        // DB error: leave the season unsettled for the authority's next boot.
        try {
            com.gashi.cobbleranked.feature.battle.WinTradeGuard.retainedPlayers(lastEnded.name, forPayout = true, seasonAuthority = isBattleServer)
        } catch (e: Exception) {
            logger.warn("[Reconcile] Season '${lastEnded.name}': retention list not frozen here (${e.message}); not settling")
            return
        }
        try {
            val (eligible, queued, claimed) = countDeliveredSeasonRewards(lastEnded.name)
            val missing = eligible - queued - claimed
            if (missing > 0) {
                logger.warn("[Reconcile] Season '${lastEnded.name}': $missing reward row(s) missing after restart (eligible=$eligible, queued=$queued, claimed=$claimed) — auto-redistributing")
                val (success, fail) = redistributeSeasonRewards(lastEnded.name)
                logger.info("[Reconcile] Season '${lastEnded.name}': re-queued $success, $fail failed")
                if (fail > 0) {
                    // not settled: the next boot must try again instead of abandoning the missing rewards
                    logger.warn("[Reconcile] Season '${lastEnded.name}' NOT marked as distributed ($fail failed); will retry on next boot")
                    return
                }
            } else {
                logger.info("[Reconcile] Season '${lastEnded.name}' reward delivery is complete (eligible=$eligible, queued=$queued, claimed=$claimed)")
            }
            // Anti win-trading: make sure every retained reward has its notice row before settling
            // (idempotent). If one cannot be stored, do not settle: the next boot retries.
            val retentionLimit = rewardRankLimit()
            for (format in BattleFormat.entries.filter { !it.isRandomBattle }) {
                try {
                    eligibleTop(format, lastEnded.name, retentionLimit, recordRetentions = true)
                } catch (e: Exception) {
                    logger.warn("[Reconcile] Season '${lastEnded.name}': retention notices for $format not stored (${e.message}); will retry on next boot")
                    return
                }
            }
            // Either way this season is settled — never recompute it again on a later boot.
            seasonRepo.markRewardsDistributed(lastEnded.name)
        } catch (e: Exception) {
            logger.error("[Reconcile] Failed to reconcile rewards for season '${lastEnded.name}'", e)
        }
    }

    /** @return how many rewards or formats failed (0 = everything queued). */
    private suspend fun distributeSeasonRewards(seasonName: String): Int {
        if (rewardManager == null) return 0

        var successCount = 0
        var failCount = 0
        val rewardLimit = rewardRankLimit()
        for (format in BattleFormat.entries.filter { !it.isRandomBattle }) {
            try {
                val topPlayers = eligibleTop(format, seasonName, rewardLimit, recordRetentions = true)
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
            } catch (e: Exception) {
                failCount++
                logger.error("Failed to load/distribute format $format for season $seasonName — skipping this format", e)
            }
        }
        if (failCount > 0) {
            logger.warn("Distributed season rewards for season $seasonName ($successCount success, $failCount FAILED). Run '/rankedadmin season redistribute $seasonName' to retry.")
        } else {
            logger.info("Distributed season rewards for season $seasonName ($successCount success, 0 failed)")
        }
        return failCount
    }

    private fun notifyOnlinePlayersSeasonEnd() {
        val server = ServiceLocator.server ?: return
        val seasonEndText = LangService.getText("season_broadcast_ended")

        server.playerManager.playerList.forEach { player ->
            player.sendMessage(seasonEndText)
        }
    }

    /**
     * Broadcast season rotation to all lobby servers via Redis.
     * Only called from battle server after season ends.
     */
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

    fun isOffSeason(): Boolean = state == SeasonState.OFF_SEASON

    fun isPaused(): Boolean = state == SeasonState.PAUSED

    fun isRankedEnabled(): Boolean = state == SeasonState.ACTIVE || state == SeasonState.PAUSED

    /**
     * Pause the current season. Blocks new ranked queue entries.
     * Only works when state is ACTIVE.
     */
    fun pauseSeason(): Boolean {
        if (state != SeasonState.ACTIVE) return false
        state = SeasonState.PAUSED
        logger.info("Season paused by admin")
        notifyPlayersPause(true)
        // Sync pause state to lobby servers via Redis
        ServiceLocator.crossServerManager?.publishSeasonPaused()
        return true
    }

    /**
     * Resume a paused season.
     * Only works when state is PAUSED.
     */
    fun resumeSeason(): Boolean {
        if (state != SeasonState.PAUSED) return false
        state = SeasonState.ACTIVE
        logger.info("Season resumed by admin")
        notifyPlayersPause(false)
        // Sync resume state to lobby servers via Redis
        ServiceLocator.crossServerManager?.publishSeasonResumed()
        return true
    }

    private fun notifyPlayersPause(paused: Boolean) {
        val server = ServiceLocator.server ?: return
        val key = if (paused) "season_paused_message" else "season_resumed_message"
        val text = LangService.getText(key)
        server.playerManager.playerList.forEach { it.sendMessage(text) }
    }

    /**
     * Set state to PAUSED (called from CrossServerManager on lobby servers via Redis sync).
     */
    fun setStatePaused() {
        if (state != SeasonState.ACTIVE) return
        state = SeasonState.PAUSED
    }

    /**
     * Set state to ACTIVE from PAUSED (called from CrossServerManager on lobby servers via Redis sync).
     */
    fun setStateResumed() {
        if (state != SeasonState.PAUSED) return
        state = SeasonState.ACTIVE
    }

    /**
     * Quick sync check for lobby servers.
     * Called before returning off-season error to give immediate retry.
     * Returns true if season is now active after sync.
     */
    suspend fun trySyncIfOffSeason(): Boolean {
        if (state != SeasonState.OFF_SEASON) return true
        if (isBattleServer) return false

        val now = config.now()
        val zoneId = config.getZoneId()
        val activeSeason = config.schedule.find { it.isActiveAt(now, zoneId) } ?: return false

        // Quick DB check
        val dbSeason = seasonRepo.findCurrent()
        if (dbSeason != null) {
            currentSeason = dbSeason
            currentScheduledSeason = activeSeason
            currentPreset = PresetLoader.load(activeSeason.preset)
            state = SeasonState.ACTIVE
            logger.info("Quick sync successful: ${dbSeason.name}")
            return true
        }
        return false
    }

    fun getSeasonArchive(): SeasonArchive = archive

    /** Get configured timezone display string */
    fun getTimezone(): String = config.timezone

    /** 2.4.0 · Scheduled end (epoch ms) of the season named [name], with the schedule's own date, time and zone. */
    fun scheduledEndMillis(name: String?): Long? = runCatching {
        if (name == null) return null
        config.schedule.firstOrNull { it.name == name }?.getEndDateTime(config.getZoneId())?.toInstant()?.toEpochMilli()
    }.getOrNull()

    fun getRemainingDays(): Int {
        val scheduled = currentScheduledSeason ?: return 0
        val now = config.now()
        val zoneId = config.getZoneId()
        return ChronoUnit.DAYS.between(now, scheduled.getEndDateTime(zoneId)).toInt().coerceAtLeast(0)
    }

    /** Get remaining time as formatted string (e.g., "5d 12h 30m") */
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

    /**
     * Start the periodic ELO decay background task.
     * Should be called after initialize() when season is active.
     */
    fun startEloDecayTask() {
        eloDecayJob?.cancel()
        if (!isBattleServer) {
            logger.info("[Season] ELO decay not started: this server is not the season authority")
            return
        }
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

        // Cross-server: acquire Redis lock so only one server runs the decay per interval
        val crossServer = ServiceLocator.crossServerManager
        val redis = crossServer?.getRedisManager()
        val lockKey = "cobbleranked:elo_decay_lock"
        val serverId = crossServer?.serverId ?: "single"

        val hasLock = if (crossServer?.isEnabled == true && redis != null) {
            // TTL = half the interval, ensures lock expires before next run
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

                // Notify affected online players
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
