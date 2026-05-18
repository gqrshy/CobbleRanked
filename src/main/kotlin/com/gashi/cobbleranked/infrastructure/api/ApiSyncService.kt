package com.gashi.cobbleranked.infrastructure.api

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.stats.BattlePokemonSnapshot
import com.gashi.cobbleranked.core.model.stats.UsageStatistics
import com.gashi.cobbleranked.feature.stats.UsageStatsService
import com.gashi.cobbleranked.infrastructure.config.model.ApiConfig
import com.gashi.cobbleranked.infrastructure.config.model.ApiEloTierConfig
import com.gashi.cobbleranked.integration.crossserver.CrossServerManager
import com.cobblemon.mod.common.pokemon.Pokemon
import com.mojang.authlib.GameProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID

/**
 * Periodic API sync service.
 */
class ApiSyncService(
    private val config: ApiConfig,
    private val scope: CoroutineScope
) {
    private val apiClient = ApiClient(
        baseUrl = config.endpoint.baseUrl,
        auth = config.auth,
        http = config.http,
        debug = config.debug
    )
    private var syncJob: Job? = null
    private var lastSyncTime: Instant? = null
    private var lastUsageStatsHash: Int = 0
    private var lastLeaderboardHash: Int = 0

    fun start() {
        if (!config.enabled) {
            CobbleRankedMod.logger.info("[API] Web API sync is disabled")
            return
        }
        if (!shouldThisServerSync()) {
            CobbleRankedMod.logger.info("[API] This server is not responsible for API sync (lobby server in cross-server mode)")
            return
        }
        startPeriodicSync()
        CobbleRankedMod.logger.info("[API] Web API sync started (interval: ${config.sync.intervalMinutes} minutes)")
    }

    private fun shouldThisServerSync(): Boolean {
        val crossServerManager: CrossServerManager? = ServiceLocator.crossServerManager
        if (crossServerManager == null || !crossServerManager.isEnabled) return true
        if (config.crossServer.battleServerOnly) return crossServerManager.isBattleServer()
        return true
    }

    private fun startPeriodicSync() {
        val intervalMs = config.sync.intervalMinutes * 60 * 1000L
        syncJob = scope.launch {
            delay(60_000L)  // 60s initial delay before first sync
            while (isActive) {
                if (shouldThisServerSync()) {
                    try {
                        performSync()
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("[API] Sync failed: ${e.message}", e)
                    }
                }
                delay(intervalMs)
            }
        }
    }

    suspend fun performSync(): SyncResult {
        val startTime = System.currentTimeMillis()
        var usageStatsSynced = false
        var leaderboardSynced = false
        val errors = mutableListOf<String>()

        if (config.debug.logTiming) {
            CobbleRankedMod.logger.info("[API] Starting sync...")
        }

        if (config.sync.push.enabled) {
            if (config.sync.dataTypes.usageStats) {
                try {
                    usageStatsSynced = pushUsageStats()
                } catch (e: Exception) {
                    errors.add("Usage stats push failed: ${e.message}")
                    CobbleRankedMod.logger.error("[API] Usage stats push failed: ${e.message}", e)
                }
            }

            if (config.sync.dataTypes.leaderboard) {
                try {
                    leaderboardSynced = pushLeaderboard()
                } catch (e: Exception) {
                    errors.add("Leaderboard push failed: ${e.message}")
                    CobbleRankedMod.logger.error("[API] Leaderboard push failed: ${e.message}", e)
                }
            }
        }

        lastSyncTime = Instant.now()
        val duration = System.currentTimeMillis() - startTime
        if (config.debug.logTiming) {
            CobbleRankedMod.logger.info("[API] Sync completed in ${duration}ms")
        }

        return SyncResult(
            success = errors.isEmpty(),
            usageStatsSynced = usageStatsSynced,
            leaderboardSynced = leaderboardSynced,
            errors = errors,
            durationMs = duration
        )
    }

    private suspend fun pushUsageStats(): Boolean {
        val usageStatsService = ServiceLocator.usageStatsService ?: return false
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return false
        val serverId = ServiceLocator.crossServerManager?.serverId ?: "single-server"

        val payload = buildUsageStatsPayload(usageStatsService, serverId, seasonName)

        if (config.sync.push.onlyIfChanged) {
            val hash = payload.hashCode()
            if (hash == lastUsageStatsHash) {
                if (config.debug.logRequests) {
                    CobbleRankedMod.logger.debug("[API] Usage stats unchanged, skipping push")
                }
                return false
            }
            lastUsageStatsHash = hash
        }

        val success = apiClient.post(config.endpoint.paths.pushUsageStats, payload, ApiUsageStatsPayload.serializer())
        if (success) {
            CobbleRankedMod.logger.info("[API] Usage stats pushed successfully")
        }
        return success
    }

    private suspend fun pushLeaderboard(): Boolean {
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return false
        val serverId = ServiceLocator.crossServerManager?.serverId ?: "single-server"

        val payload = buildLeaderboardPayload(serverId, seasonName)

        if (config.sync.push.onlyIfChanged) {
            val hash = payload.hashCode()
            if (hash == lastLeaderboardHash) {
                if (config.debug.logRequests) {
                    CobbleRankedMod.logger.debug("[API] Leaderboard unchanged, skipping push")
                }
                return false
            }
            lastLeaderboardHash = hash
        }

        val success = apiClient.post(config.endpoint.paths.pushLeaderboard, payload, ApiLeaderboardPayload.serializer())
        if (success) {
            CobbleRankedMod.logger.info("[API] Leaderboard pushed successfully")
        }
        return success
    }

    private suspend fun buildUsageStatsPayload(
        usageStatsService: UsageStatsService,
        serverId: String,
        seasonName: String
    ): ApiUsageStatsPayload {
        val enabledFormats = BattleFormat.enabledFormats().map { it.name }
        val eloTiers = config.sync.dataTypes.eloTiers
        val formatStats = linkedMapOf<String, ApiFormatUsageStats>()

        for (format in enabledFormats) {
            val tierStats = linkedMapOf<String, ApiTierUsageStats>()
            for (tier in eloTiers) {
                val stats = usageStatsService.calculateStatistics(seasonName, format, tier.minElo, tier.maxElo)
                if (stats.totalBattles <= 0) continue

                val tierKey = if (tier.maxElo == Int.MAX_VALUE) "${tier.minElo}+" else "${tier.minElo}-${tier.maxElo}"
                val maxEloForPayload = if (tier.maxElo == Int.MAX_VALUE) null else tier.maxElo
                tierStats[tierKey] = stats.toApiTierStats(tier.minElo, maxEloForPayload)
            }
            if (tierStats.isNotEmpty()) {
                formatStats[format] = ApiFormatUsageStats(format, tierStats)
            }
        }

        return ApiUsageStatsPayload(serverId, seasonName, Instant.now().toString(), formatStats)
    }

    private suspend fun buildLeaderboardPayload(serverId: String, seasonName: String): ApiLeaderboardPayload {
        val formats = BattleFormat.entries.filter { !it.isRandomBattle }
        val formatLeaderboards = linkedMapOf<String, ApiFormatLeaderboard>()

        for (format in formats) {
            val limit = config.sync.leaderboardLimit.let { if (it <= 0) Int.MAX_VALUE else it }
            val topPlayers = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, limit)
            val players = topPlayers.mapIndexed { index, stats ->
                val playerName = resolvePlayerNameFromStats(stats)
                stats.toApiLeaderboardEntry(index + 1, playerName)
            }
            if (players.isNotEmpty()) {
                formatLeaderboards[format.name] = ApiFormatLeaderboard(format.name, players)
            }
        }

        return ApiLeaderboardPayload(serverId, seasonName, Instant.now().toString(), formatLeaderboards)
    }

    private fun resolvePlayerNameFromStats(stats: FormatStats): String = resolvePlayerName(stats.uuid)

    fun getStatus(): ApiSyncStatus = ApiSyncStatus(
        enabled = config.enabled,
        isRunning = syncJob?.isActive == true,
        lastSyncTime = lastSyncTime,
        nextSyncTime = lastSyncTime?.plusSeconds(config.sync.intervalMinutes.toLong() * 60),
        isBattleServer = shouldThisServerSync()
    )

    /**
     * Push a battle replay immediately after battle ends.
     * Uses the Showdown protocol log captured from Cobblemon's PokemonBattle.
     */
    suspend fun pushBattleReplay(
        match: Match,
        result: MatchResult,
        teams: Map<UUID, List<Pokemon>>
    ) {
        if (!config.enabled || !config.sync.push.enabled || !config.sync.dataTypes.battleReplays) return
        if (result.battleLog.isEmpty()) return

        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return
        val serverId = ServiceLocator.crossServerManager?.serverId ?: "single-server"

        val players = mutableListOf<ApiReplayPlayer>()
        for ((uuid, team) in teams) {
            val playerName = resolvePlayerName(uuid)
            val isWinner = uuid in result.winnerUuids
            val speciesNames = team.map { formatPokemonSpecies(it) }
            players.add(ApiReplayPlayer(uuid.toString(), playerName, speciesNames, isWinner))
        }

        val payload = ApiBattleReplayPayload(
            matchId = match.id.toString(),
            serverId = serverId,
            seasonName = seasonName,
            format = match.format.name,
            timestamp = Instant.now().toString(),
            turnCount = result.turnCount,
            players = players,
            battleLog = result.battleLog,
            endReason = result.reason.name
        )

        try {
            val success = apiClient.post(config.endpoint.paths.pushBattleReplay, payload, ApiBattleReplayPayload.serializer())
            if (success) {
                CobbleRankedMod.logger.info("[API] Battle replay pushed for match ${match.id}")
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[API] Battle replay push failed: ${e.message}", e)
        }
    }

    /**
     * Push an individual match result immediately after battle ends.
     * Includes ELO changes, team compositions, and per-player stats.
     */
    suspend fun pushMatchResult(
        match: Match,
        result: MatchResult,
        teams: Map<UUID, List<Pokemon>>,
        eloChanges: Map<UUID, Pair<Int, Int>>  // uuid -> (eloBefore, eloChange)
    ) {
        if (!config.enabled || !config.sync.push.enabled || !config.sync.dataTypes.matchResults) return

        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return
        val serverId = ServiceLocator.crossServerManager?.serverId ?: "single-server"

        val players = mutableListOf<ApiMatchPlayer>()
        for ((uuid, team) in teams) {
            val playerName = resolvePlayerName(uuid)
            val isWinner = uuid in result.winnerUuids
            val (eloBefore, eloChange) = eloChanges[uuid] ?: (1000 to 0)
            val faintedCount = result.faintedCounts[uuid] ?: 0
            val teamPokemon = team.map { pokemon ->
                ApiMatchPokemon(
                    species = formatPokemonSpecies(pokemon),
                    ability = pokemon.ability.displayName,
                    item = extractItemName(pokemon),
                    moves = pokemon.moveSet.getMoves().mapNotNull { it?.displayName?.string },
                    nature = pokemon.effectiveNature.displayName,
                    evSpread = formatEvSpread(pokemon)
                )
            }
            players.add(ApiMatchPlayer(
                uuid = uuid.toString(),
                playerName = playerName,
                eloBefore = eloBefore,
                eloAfter = eloBefore + eloChange,
                eloChange = eloChange,
                team = teamPokemon,
                isWinner = isWinner,
                faintedCount = faintedCount
            ))
        }

        val durationSeconds = java.time.Duration.between(match.startedAt, Instant.now()).seconds

        val payload = ApiMatchResultPayload(
            matchId = match.id.toString(),
            serverId = serverId,
            seasonName = seasonName,
            format = match.format.name,
            matchType = match.type.name,
            timestamp = Instant.now().toString(),
            durationSeconds = durationSeconds,
            endReason = result.reason.name,
            players = players
        )

        try {
            val success = apiClient.post(config.endpoint.paths.pushMatchResult, payload, ApiMatchResultPayload.serializer())
            if (success) {
                CobbleRankedMod.logger.info("[API] Match result pushed for match ${match.id}")
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[API] Match result push failed: ${e.message}", e)
        }
    }

    private fun resolvePlayerName(uuid: UUID): String {
        val server = ServiceLocator.server ?: return "Player_${uuid.toString().take(8)}"
        val profile: GameProfile? = server.userCache?.getByUuid(uuid)?.orElse(null)
        return profile?.name ?: "Player_${uuid.toString().take(8)}"
    }

    private fun formatPokemonSpecies(pokemon: Pokemon): String {
        val speciesName = pokemon.species.name
        val formName = pokemon.form.name
        return if (formName.equals("Normal", ignoreCase = true) || formName.isBlank()) {
            speciesName
        } else {
            "$speciesName-$formName"
        }
    }

    private fun extractItemName(pokemon: Pokemon): String {
        val heldItem = pokemon.heldItem()
        if (heldItem.isEmpty) return "None"
        return heldItem.name.string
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

    fun shutdown() {
        syncJob?.cancel()
        CobbleRankedMod.logger.info("[API] Web API sync service shut down")
    }

    data class SyncResult(
        val success: Boolean,
        val usageStatsSynced: Boolean,
        val leaderboardSynced: Boolean,
        val errors: List<String>,
        val durationMs: Long
    )

    data class ApiSyncStatus(
        val enabled: Boolean,
        val isRunning: Boolean,
        val lastSyncTime: Instant?,
        val nextSyncTime: Instant?,
        val isBattleServer: Boolean
    )
}
