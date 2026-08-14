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
import com.gashi.cobbleranked.integration.gashilibs.GashiLibsIntegration
import com.gashi.cobbleranked.integration.permission.PermissionService
import com.gashi.cobbleranked.feature.randombattle.RandbatsUpdateService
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

    fun isInitialized(): Boolean = initialized

    var modScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
            _permissionService = it
        }

    private var _crossServerManager: CrossServerManager? = null
    val crossServerManager: CrossServerManager? get() = _crossServerManager

    private var _apiSyncService: ApiSyncService? = null
    val apiSyncService: ApiSyncService? get() = _apiSyncService

    private var _randbatsUpdateService: RandbatsUpdateService? = null
    val randbatsUpdateService: RandbatsUpdateService? get() = _randbatsUpdateService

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

        GashiLibsIntegration.initialize()

        database.initialize()

        _seasonManager = SeasonManager(
            seasonRepo = seasonRepository,
            formatStatsRepo = formatStatsRepository,
            config = config.season,
            crossServerConfig = config.main.crossServer,
            rewardManager = rewardManager,
            scope = modScope,
            basePath = configPath
        ).also { it.initialize() }

        if (config.main.crossServer.enabled) {
            _crossServerManager = CrossServerManager(server, config.main.crossServer)
        }

        if (config.api.enabled && config.api.sync.push.enabled) {
            _apiSyncService = ApiSyncService(config.api, modScope).also { it.start() }
        }

        _randbatsUpdateService = RandbatsUpdateService(config.battle.randomBattle.autoUpdate, modScope)

        queueManager.setOnMatchFound { battleCoordinator.startMatch(it) }

        registerTimers()
        seasonManager?.startEloDecayTask()
        _missionService = missionService
        initialized = true
    }

    private fun registerTimers() {
        var matchTick = 0
        var seasonTick = 0
        var announcementTick = 0
        var cleanupTick = 0
        val matchInterval = 40
        val seasonInterval = (config.season.checkIntervalMinutes * 60 * 20).coerceAtLeast(20)
        val announcementInterval = (config.season.announcements.intervalMinutes * 60 * 20).coerceAtLeast(20)
        val cleanupInterval = 5 * 60 * 20
        val isCrossServer = config.main.crossServer.enabled

        ServerTickEvents.END_SERVER_TICK.register { _ ->
            val hasPlayers = server?.playerManager?.playerList?.isNotEmpty() == true

            if (++matchTick >= matchInterval) {
                matchTick = 0
                if (hasPlayers && !isCrossServer) {
                    modScope.launch {
                        try {
                            queueManager.processMatchmaking()
                        } catch (e: Exception) {
                            CobbleRankedMod.logger.error("[CobbleRanked] Error during matchmaking: ${e.message}", e)
                        }
                    }
                }
            }
            if (++seasonTick >= seasonInterval) {
                seasonTick = 0
                val shouldRunSeason = !isCrossServer || crossServerManager?.isBattleServer() == true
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
                    try {
                        AnnouncementService.broadcastSeasonAnnouncement()
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("[CobbleRanked] Error during announcement: ${e.message}", e)
                    }
                }
            }
            if (++cleanupTick >= cleanupInterval) {
                cleanupTick = 0
                try {
                    queueManager.cleanupExpired()
                    com.gashi.cobbleranked.feature.arena.PositionService.cleanupExpired()
                    com.gashi.cobbleranked.core.service.DailyEloTracker.cleanup()
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[CobbleRanked] Error during cleanup: ${e.message}", e)
                }
            }
        }
    }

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
            scope = modScope,
            basePath = configPath
        ).also { it.initialize() }

        seasonManager?.startEloDecayTask()
        return true
    }

    fun reloadRewardConfig(): Boolean {
        val newRewardConfig = ConfigLoader.reload(
            configPath.resolve("rewards.yaml"),
            com.gashi.cobbleranked.infrastructure.config.model.RewardConfig.serializer()
        ) ?: return false

        _config = config.copy(rewards = newRewardConfig)
        _rewardManager?.reloadConfig(newRewardConfig)
        return true
    }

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

    fun reloadMissionConfig(): Boolean {
        val newMissionConfig = ConfigLoader.reload(
            configPath.resolve("missions.yaml"),
            com.gashi.cobbleranked.infrastructure.config.model.MissionConfig.serializer()
        ) ?: return false

        _config = config.copy(missions = newMissionConfig)
        _missionService?.reloadConfig(newMissionConfig)
        return true
    }

    fun reloadBattleConfig(): Boolean {
        val newBattleConfig = ConfigLoader.reload(
            configPath.resolve("battle.yaml"),
            com.gashi.cobbleranked.infrastructure.config.model.BattleConfig.serializer()
        ) ?: return false

        _config = config.copy(battle = newBattleConfig)
        return true
    }

    suspend fun reloadRandbats() {
        _randbatsUpdateService?.ensureLoaded()
    }

    fun shutdown() {
        if (!initialized) return
        modScope.cancel()
        TurnTimerService.shutdown()
        BattleTimerService.shutdown()
        PlayerTimerService.shutdown()
        _queueManager?.shutdown()
        _missionService?.shutdown()
        _crossServerManager?.shutdown()
        _apiSyncService?.shutdown()
        _randbatsUpdateService?.stop()
        _database?.close()
        _config = null
        server = null
        initialized = false
    }
}
