package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

/**
 * API configuration for CobbleRanked external integrations.
 */
@Serializable
data class ApiConfig(
    val enabled: Boolean = false,
    val endpoint: ApiEndpointConfig = ApiEndpointConfig(),
    val auth: ApiAuthConfig = ApiAuthConfig(),
    val sync: ApiSyncConfig = ApiSyncConfig(),
    val crossServer: ApiCrossServerConfig = ApiCrossServerConfig(),
    val http: ApiHttpConfig = ApiHttpConfig(),
    val debug: ApiDebugConfig = ApiDebugConfig()
)

@Serializable
data class ApiEndpointConfig(
    val baseUrl: String = "https://api.yourserver.com/cobbleranked",
    val paths: ApiPathConfig = ApiPathConfig()
)

@Serializable
data class ApiPathConfig(
    val players: String = "/api/players",
    val matches: String = "/api/matches",
    val pushUsageStats: String = "/api/usage-stats",
    val pushLeaderboard: String = "/api/leaderboard",
    val pushBattleReplay: String = "/api/battle-replay",
    val pushMatchResult: String = "/api/match-result",
    val seasons: String = "/api/seasons"
)

@Serializable
data class ApiAuthConfig(
    val apiKey: String = "",
    val headers: Map<String, String> = emptyMap()
)

@Serializable
data class ApiSyncConfig(
    val intervalMinutes: Int = 60,
    val leaderboardLimit: Int = 100,
    val matchHistoryUrl: String = "",
    val dataTypes: ApiDataTypesConfig = ApiDataTypesConfig(),
    val push: ApiPushConfig = ApiPushConfig(),
    val pull: ApiPullConfig = ApiPullConfig()
)

@Serializable
data class ApiDataTypesConfig(
    val players: Boolean = false,
    val matches: Boolean = false,
    val usageStats: Boolean = true,
    val leaderboard: Boolean = true,
    val battleReplays: Boolean = false,
    val matchResults: Boolean = false,
    val eloTiers: List<ApiEloTierConfig> = listOf(
        ApiEloTierConfig(0),
        ApiEloTierConfig(1300),
        ApiEloTierConfig(1500),
        ApiEloTierConfig(1700)
    )
)

@Serializable
data class ApiPushConfig(
    val enabled: Boolean = false,
    val batchIntervalSeconds: Int = 30,
    val onlyIfChanged: Boolean = true
)

@Serializable
data class ApiPullConfig(
    val enabled: Boolean = false,
    val batchIntervalSeconds: Int = 60
)

@Serializable
data class ApiCrossServerConfig(
    val battleServerOnly: Boolean = true
)

@Serializable
data class ApiHttpConfig(
    val timeoutSeconds: Int = 30,
    val retryAttempts: Int = 3,
    val retryDelaySeconds: Int = 5
)

@Serializable
data class ApiDebugConfig(
    val logRequests: Boolean = false,
    val logTiming: Boolean = false
)

@Serializable
data class ApiEloTierConfig(
    val minElo: Int,
    val maxElo: Int = Int.MAX_VALUE
)
