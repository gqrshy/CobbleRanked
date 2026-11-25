package com.gashi.cobbleranked

import com.gashi.cobbleranked.core.repository.*
import com.gashi.cobbleranked.core.service.*
import com.gashi.cobbleranked.feature.arena.ArenaManager
import com.gashi.cobbleranked.feature.queue.RecentOpponentTracker
import com.gashi.cobbleranked.feature.battle.BattleCoordinator
import com.gashi.cobbleranked.feature.battle.BattleStateManager
import com.gashi.cobbleranked.feature.battle.BattleTimerService
import com.gashi.cobbleranked.feature.battle.PlayerTimerService
import com.gashi.cobbleranked.feature.battle.TurnTimerService
import com.gashi.cobbleranked.feature.battle.handler.*
import com.gashi.cobbleranked.feature.queue.QueueManager
import com.gashi.cobbleranked.feature.mission.MissionService
import com.gashi.cobbleranked.feature.reward.RewardManager
import com.gashi.cobbleranked.feature.season.AnnouncementService
import com.gashi.cobbleranked.feature.season.SeasonManager
import com.gashi.cobbleranked.feature.stats.UsageStatsService
import com.gashi.cobbleranked.feature.stats.export.UsageStatsExporter
import com.gashi.cobbleranked.integration.crossserver.CrossServerManager
import com.gashi.cobbleranked.integration.permission.PermissionService
import com.gashi.cobbleranked.infrastructure.api.ApiSyncService
import com.gashi.cobbleranked.infrastructure.config.AppConfig
import com.gashi.cobbleranked.infrastructure.config.ConfigLoader
import com.gashi.cobbleranked.infrastructure.config.PresetLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.infrastructure.database.Database
import com.gashi.cobbleranked.infrastructure.database.DatabaseFactory
import com.gashi.cobbleranked.api.event.CobbleRankedEvents
import com.gashi.cobbleranked.integration.cobblemon.CobblemonBattleAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.server.MinecraftServer
import kotlin.io.path.Path

object ServiceLocator {
    private var initialized = false
    var server: MinecraftServer? = null
        private set

    /**
     * Check if ServiceLocator has been initialized.
     * Used for debug logging that requires access to config.
     */
    fun isInitialized(): Boolean = initialized

    // FIX (audit E2): use IO dispatcher because most of what we launch is blocking JDBC.
    // Default's parallelism = available CPUs and would starve under DB load.
    var modScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private set
    private val configPath = Path("config/cobbleranked")

    @Volatile
    private var _config: AppConfig? = null
    val config: AppConfig
        get() = _config ?: ConfigLoader.load(configPath).also { _config = it }

    private var _database: Database? = null
    val database: Database
        get() = _database ?: DatabaseFactory.create(config).also { _database = it }

    val playerStatsRepository: PlayerStatsRepository get() = database.playerStatsRepository
    val formatStatsRepository: FormatStatsRepository get() = database.formatStatsRepository
    val seasonRepository: SeasonRepository get() = database.seasonRepository
    val rewardRepository: RewardRepository get() = database.rewardRepository

    val recentOpponentTracker: RecentOpponentTracker by lazy {
        val avoidConfig = config.matchmaking.recentOpponentAvoidance
        RecentOpponentTracker(
            avoidCount = avoidConfig.avoidCount,
            expirationSeconds = avoidConfig.expirationSeconds,
            minimumQueueSize = avoidConfig.minimumQueueSize,
            relaxAfterSeconds = avoidConfig.relaxAfterSeconds.toLong()
        )
    }

    val matchmakingService: MatchmakingService by lazy {
        DefaultMatchmakingService(config.matchmaking, recentOpponentTracker)
    }

    private var _queueManager: QueueManager? = null
    val queueManager: QueueManager
        get() = _queueManager ?: QueueManager(matchmakingService).also { _queueManager = it }

    private var _arenaManager: ArenaManager? = null
    val arenaManager: ArenaManager
        get() = _arenaManager ?: ArenaManager(config.arenas, configPath.resolve("arenas.yaml")).also { _arenaManager = it }

    val battleStateManager: BattleStateManager by lazy { BattleStateManager() }
    val cobblemonAdapter: CobblemonBattleAdapter by lazy { CobblemonBattleAdapter() }

    private var _seasonManager: SeasonManager? = null
    val seasonManager: SeasonManager? get() = _seasonManager

    /**
     * Get the current season name with fallback logic.
     */
    suspend fun getCurrentSeasonName(): String {
        seasonManager?.currentSeason?.name?.let { return it }
        seasonRepository.findCurrent()?.name?.let { return it }
        return "Unknown"
    }

    private var _rewardManager: RewardManager? = null
    val rewardManager: RewardManager
        get() = _rewardManager ?: RewardManager(rewardRepository, config.rewards).also { _rewardManager = it }

    val missionRepository: MissionRepository get() = database.missionRepository
    val usageStatsRepository: UsageStatsRepository? get() = _database?.usageStatsRepository
    val cosmeticRepository: com.gashi.cobbleranked.core.repository.CosmeticRepository
        get() = database.cosmeticRepository

    private var _missionService: MissionService? = null
    val missionService: MissionService
        get() = _missionService ?: MissionService(missionRepository, config.missions, modScope).also { _missionService = it }

    private var _usageStatsService: UsageStatsService? = null
    val usageStatsService: UsageStatsService?
        get() = usageStatsRepository?.let { repo ->
            _usageStatsService ?: UsageStatsService(repo).also { _usageStatsService = it }
        }

    private var _usageStatsExporter: UsageStatsExporter? = null
    val usageStatsExporter: UsageStatsExporter?
        get() = usageStatsService?.let { service ->
            _usageStatsExporter ?: UsageStatsExporter(service).also { _usageStatsExporter = it }
        }

    private var _permissionService: PermissionService? = null
    val permissionService: PermissionService
        get() = _permissionService ?: PermissionService(config.luckPerms).also {
            it.initialize()
            CobbleRankedEvents.RANK_CHANGED.register { uuid, oldTier, newTier ->
                modScope.launch {
                    it.updateRankPermissions(uuid, oldTier.name, newTier.name)
                }
            }
            _permissionService = it
        }

    private var _crossServerManager: CrossServerManager? = null
    val crossServerManager: CrossServerManager? get() = _crossServerManager

    private var _globalQueue: com.gashi.cobbleranked.feature.global.GlobalQueueService? = null
    /** Shared Kanto+Kalos queue; null when globalQueue.enabled is false. */
    val globalQueue: com.gashi.cobbleranked.feature.global.GlobalQueueService? get() = _globalQueue

    private var _apiSyncService: ApiSyncService? = null
    val apiSyncService: ApiSyncService? get() = _apiSyncService

    val battleCoordinator: BattleCoordinator by lazy {
        BattleCoordinator(arenaManager, battleStateManager, PrepareHandler(), TeamSelectionHandler(),
            LeadSelectionHandler(), StartHandler(cobblemonAdapter), EndHandler(playerStatsRepository, formatStatsRepository), modScope)
    }

    suspend fun initialize(server: MinecraftServer) {
        require(!initialized) { "ServiceLocator already initialized" }
        this.server = server
        modScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        LangService.initialize(config.main.language)

        PresetLoader.initialize(configPath)

        val glicko2Config = config.elo.glicko2
        Glicko2Service.systemConstant = glicko2Config.systemConstant
        Glicko2Service.rdDecayDays = glicko2Config.rdDecayDays
        Glicko2Service.initializeDefaults(glicko2Config.startingRD, glicko2Config.startingVolatility, glicko2Config.maxRatingChange)

        database.initialize()

        _seasonManager = SeasonManager(
            seasonRepo = seasonRepository,
            formatStatsRepo = formatStatsRepository,
            config = config.season,
            crossServerConfig = config.main.crossServer,
            rewardManager = rewardManager,
            seasonAuthority = config.main.seasonAuthority,
            scope = modScope,
            basePath = configPath
        ).also { it.initialize() }

        if (config.main.crossServer.enabled) {
            _crossServerManager = CrossServerManager(server, config.main.crossServer)
        }

        if (config.main.globalQueue.enabled) {
            if (config.main.crossServer.enabled) {
                CobbleRankedMod.logger.error("[CobbleRanked] globalQueue and crossServer are both enabled; globalQueue stays OFF. Disable crossServer.")
            } else {
                try {
                    _globalQueue = com.gashi.cobbleranked.feature.global.GlobalQueueService(server, config.main.globalQueue)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[CobbleRanked] Global queue could not start, local queue only: ${e.message}", e)
                }
            }
        }

        if (config.api.enabled && config.api.sync.push.enabled) {
            _apiSyncService = ApiSyncService(config.api, modScope).also { it.start() }
        }

        // startMatch returns null when no arena is free → report false so the players stay
        // queued and the next matchmaking tick retries instead of silently dropping them.
        queueManager.setOnMatchFound { battleCoordinator.startMatch(it) != null }

        // Cosmetics: bind the optional SCC economy bridge and hook the battle effects. Both degrade
        // cleanly — no CustomCoreSCC just means purchases are disabled, not a broken mod.
        if (config.cosmetics.enabled) {
            com.gashi.cobbleranked.integration.economy.SccBridge.bind()
            com.gashi.cobbleranked.feature.cosmetics.CosmeticBattleListener.register()
        }

        registerTimers()
        seasonManager?.startEloDecayTask()

        // Clickable rank-up nudge: when a player reaches a new tier, tell them and let one click
        // take them straight to the GUI so they go look at what they just unlocked. Rank-DOWNS stay
        // silent on purpose (no need to rub it in).
        CobbleRankedEvents.RANK_CHANGED.register { uuid, oldTier, newTier ->
            if (newTier.ordinal > oldTier.ordinal) {
                server?.execute {
                    val p = server?.playerManager?.getPlayer(uuid) ?: return@execute
                    val hover = net.minecraft.text.Text.literal(LangService.getColored("rank_up_notify_hover"))
                    val msg = net.minecraft.text.Text.literal(
                        LangService.getColored("rank_up_notify", "{tier}" to newTier.displayName)
                    ).styled { style ->
                        style.withClickEvent(
                            net.minecraft.text.ClickEvent(
                                net.minecraft.text.ClickEvent.Action.RUN_COMMAND, "/ranked"
                            )
                        ).withHoverEvent(
                            net.minecraft.text.HoverEvent(
                                net.minecraft.text.HoverEvent.Action.SHOW_TEXT, hover
                            )
                        )
                    }
                    p.sendMessage(msg)
                }
            }
        }

        // Startup + recurring 6h sweep of expired pending_rewards (no-op unless rewardExpiryDays > 0).
        modScope.launch {
            _rewardManager?.sweepExpiredRewards()
            while (true) {
                kotlinx.coroutines.delay(6L * 60L * 60L * 1000L)
                _rewardManager?.sweepExpiredRewards()
            }
        }

        // Startup self-heal: if the last season's reward distribution was interrupted (e.g. the
        // distributing instance was killed mid-way), re-queue the missing rows. Idempotent. Only the
        // season authority (single-server, or the designated battle server) runs it.
        modScope.launch {
            try {
                val isSeasonAuthority = config.main.seasonAuthority && (!config.main.crossServer.enabled ||
                    crossServerManager?.isBattleServer() == true)
                if (isSeasonAuthority) {
                    seasonManager?.reconcileLastEndedSeasonRewards()
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[CobbleRanked] Startup reward reconciliation failed: ${e.message}", e)
            }
            // 2.3.15 · legacy «scdk unavez» rows → versioned format, so builds of both ages read them whole (any server)
            // on its own coroutine: it never delays the ticket reconcile below
            modScope.launch {
                try {
                    val n = rewardRepository.normalizarUnaVez()
                    CobbleRankedMod.logger.info("[Rewards] scdk unavez rows normalized at startup: $n")
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[Rewards] scdk unavez normalization failed: ${e.message}", e)
                }
            }
        }
        // 2.3.3 · Buzón tickets of unclaimed prizes (payout servers only; idempotent per row). 2.3.30 · on their own
        // coroutine: tickets of rows that already exist never wait for the rebuild of an interrupted distribution
        // above (rows that rebuild writes request their own ticket when saved) (Codex cierre 27)
        modScope.launch {
            try {
                com.gashi.cobbleranked.feature.reward.BilletePremio.conciliarAlArrancar()
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[Buzon] startup ticket reconcile failed: ${e.message}", e)
            }
        }
        initialized = true
    }

    private fun registerTimers() {
        var matchTick = 0
        var seasonTick = 0
        var announcementTick = 0
        var cleanupTick = 0
        var watchdogTick = 0
        val matchInterval = 40
        val seasonInterval = (config.season.checkIntervalMinutes * 60 * 20).coerceAtLeast(20)
        val announcementInterval = (config.season.announcements.intervalMinutes * 60 * 20).coerceAtLeast(20)
        val cleanupInterval = 5 * 60 * 20  // 5 minutes
        val watchdogInterval = 60  // 3s — turn-timer freeze backstop
        val isCrossServer = config.main.crossServer.enabled

        ServerTickEvents.END_SERVER_TICK.register { _ ->
            val hasPlayers = server?.playerManager?.playerList?.isNotEmpty() == true

            if (++matchTick >= matchInterval) {
                matchTick = 0
                if (hasPlayers && !isCrossServer && _globalQueue?.healthy != true) {
                    // With the global queue on and Redis healthy, GlobalQueueService pairs the shared queue; if Redis is down, this local pairing takes over.

                    modScope.launch {
                        try {
                            queueManager.processMatchmaking()
                        } catch (e: Exception) {
                            CobbleRankedMod.logger.error("[CobbleRanked] Error during matchmaking: ${e.message}", e)
                        }
                    }
                } else if (hasPlayers && isCrossServer && crossServerManager?.isBattleServer() == true) {
                    // FIX (audit E9): cross-server battle servers must drive matchmaking by
                    // polling `globalQueueManager.tryMatchPlayers`. The cross-server `QueueEntry`
                    // has a different shape (serverId, playerName, joinTime as Long) than the
                    // local one (joinedAt as Instant) so we project field-by-field.
                    modScope.launch {
                        try {
                            crossServerManager?.globalQueueManager
                                ?.tryMatchPlayers()
                                ?.ifPresent { csPair ->
                                    fun toLocal(e: com.gashi.cobbleranked.integration.crossserver.GlobalQueueManager.QueueEntry) =
                                        com.gashi.cobbleranked.core.service.QueueEntry(
                                            uuid = e.playerUuid,
                                            format = e.format,
                                            elo = e.elo,
                                            joinedAt = java.time.Instant.ofEpochMilli(e.joinTime),
                                            isRanked = e.isRanked
                                        )
                                    val localPair = com.gashi.cobbleranked.core.service.MatchPair(
                                        player1 = toLocal(csPair.player1),
                                        player2 = toLocal(csPair.player2)
                                    )
                                    battleCoordinator.startMatchDirectly(localPair)
                                }
                        } catch (e: Exception) {
                            CobbleRankedMod.logger.error("[CobbleRanked] Cross-server matchmaking error: ${e.message}", e)
                        }
                    }
                }
            }
            if (++seasonTick >= seasonInterval) {
                seasonTick = 0
                // Every server runs it: non-authorities only follow the DB inside checkSeasonRotation.
                val shouldRunSeason = true
                if (shouldRunSeason) {
                    modScope.launch {
                        try {
                            seasonManager?.checkSeasonRotation()
                        } catch (e: Exception) {
                            CobbleRankedMod.logger.error("[CobbleRanked] Error during season check: ${e.message}", e)
                        }
                    }
                }
            }
            if (++announcementTick >= announcementInterval) {
                announcementTick = 0
                if (hasPlayers) {
                    AnnouncementService.broadcastSeasonAnnouncement()
                }
            }
            if (++cleanupTick >= cleanupInterval) {
                cleanupTick = 0
                queueManager.cleanupExpired()
                com.gashi.cobbleranked.feature.arena.PositionService.cleanupExpired()
                com.gashi.cobbleranked.core.service.DailyEloTracker.cleanup()
            }
            if (++watchdogTick >= watchdogInterval) {
                watchdogTick = 0
                if (hasPlayers) {
                    // Freeze backstop: arm any battle turn whose timer the mixin missed. Runs on the
                    // tick thread on purpose — it reads live Cobblemon battle state.
                    try {
                        com.gashi.cobbleranked.feature.battle.TurnTimerService.watchdogSweep()
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("[CobbleRanked] Turn-timer watchdog error: ${e.message}", e)
                    }
                }
            }
        }
    }

    /**
     * Reload season configuration from disk and reinitialize SeasonManager.
     * @return true if reload was successful
     */
    suspend fun reloadSeasonConfig(): Boolean {
        val newSeasonConfig = ConfigLoader.reload(
            configPath.resolve("season.yaml"),
            com.gashi.cobbleranked.infrastructure.config.model.SeasonConfig.serializer()
        ) ?: return false

        com.gashi.cobbleranked.feature.leaderboard.LeaderboardCache.clear()

        _config = config.copy(season = newSeasonConfig)

        _seasonManager = SeasonManager(
            seasonRepo = seasonRepository,
            formatStatsRepo = formatStatsRepository,
            config = newSeasonConfig,
            crossServerConfig = config.main.crossServer,
            rewardManager = rewardManager,
            seasonAuthority = config.main.seasonAuthority,
            scope = modScope,
            basePath = configPath
        ).also { it.initialize() }

        seasonManager?.startEloDecayTask()
        return true
    }

    /**
     * Reload reward configuration from disk and update RewardManager.
     */
    fun reloadRewardConfig(): Boolean {
        val newRewardConfig = ConfigLoader.reload(
            configPath.resolve("rewards.yaml"),
            com.gashi.cobbleranked.infrastructure.config.model.RewardConfig.serializer()
        ) ?: return false

        _config = config.copy(rewards = newRewardConfig)
        _rewardManager?.reloadConfig(newRewardConfig)
        return true
    }

    /**
     * Reload ELO/rating configuration from disk and restart decay task.
     */
    fun reloadEloConfig(): Boolean {
        val newEloConfig = ConfigLoader.reload(
            configPath.resolve("elo.yaml"),
            com.gashi.cobbleranked.infrastructure.config.model.EloConfig.serializer()
        ) ?: return false

        _config = config.copy(elo = newEloConfig)

        val glicko2Config = newEloConfig.glicko2
        Glicko2Service.systemConstant = glicko2Config.systemConstant
        Glicko2Service.rdDecayDays = glicko2Config.rdDecayDays
        Glicko2Service.initializeDefaults(glicko2Config.startingRD, glicko2Config.startingVolatility, glicko2Config.maxRatingChange)

        seasonManager?.startEloDecayTask()
        return true
    }

    /**
     * Reload mission configuration from disk and update MissionService.
     */
    fun reloadMissionConfig(): Boolean {
        val newMissionConfig = ConfigLoader.reload(
            configPath.resolve("missions.yaml"),
            com.gashi.cobbleranked.infrastructure.config.model.MissionConfig.serializer()
        ) ?: return false

        _config = config.copy(missions = newMissionConfig)
        _missionService?.reloadConfig(newMissionConfig)
        return true
    }

    fun shutdown() {
        if (!initialized) return
        // 2.3.33 · recovery queue first, while modScope (ticket re-reads) and the database are still alive (Codex cierre 31)
        try { com.gashi.cobbleranked.presentation.command.AdminCommand.pararRecuperacion() } catch (_: Throwable) {}
        // 2.4.32 · no stored-stack claim starts from now on (a flag, no I/O: game tasks are cancelled right after)
        try { com.gashi.cobbleranked.feature.reward.EntregaPremios.alApagar() } catch (_: Throwable) {}
        modScope.cancel()
        // 2.4.32 · the notes file is written only once the game tasks are cancelled (Codex cierre 12, H197)
        try { com.gashi.cobbleranked.feature.reward.EntregaPremios.alApagarFinal() } catch (_: Throwable) {}
        TurnTimerService.shutdown()
        BattleTimerService.shutdown()
        PlayerTimerService.shutdown()
        _queueManager?.shutdown()
        _missionService?.shutdown()
        _crossServerManager?.shutdown()
        _globalQueue?.shutdown()
        _globalQueue = null
        _apiSyncService?.shutdown()
        _database?.close()
        _config = null
        server = null
        initialized = false
    }
}
