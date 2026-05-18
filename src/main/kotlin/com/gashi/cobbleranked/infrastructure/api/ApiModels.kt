package com.gashi.cobbleranked.infrastructure.api

import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.stats.BattlePokemonSnapshot
import com.gashi.cobbleranked.core.model.stats.PokemonUsageStats
import com.gashi.cobbleranked.core.model.stats.UsageStatistics
import kotlinx.serialization.Serializable

// ============================================================
// Usage Stats Payload (v2.0.29: tier-based structure)
// ============================================================

@Serializable
data class ApiUsageStatsPayload(
    val serverId: String,
    val seasonName: String,
    val timestamp: String,
    val formats: Map<String, ApiFormatUsageStats>
)

@Serializable
data class ApiFormatUsageStats(
    val format: String,
    val tiers: Map<String, ApiTierUsageStats>
)

@Serializable
data class ApiTierUsageStats(
    val minElo: Int,
    val maxElo: Int? = null,
    val totalBattles: Int,
    val totalPokemon: Int,
    val species: List<ApiPokemonUsageEntry>
)

@Serializable
data class ApiPokemonUsageEntry(
    val name: String,
    val usagePercent: Double,
    val count: Int,
    val winRate: Double = 0.0,
    val abilities: Map<String, Double> = emptyMap(),
    val items: Map<String, Double> = emptyMap(),
    val moves: Map<String, Double> = emptyMap(),
    val natures: Map<String, Double> = emptyMap(),
    val evSpreads: Map<String, Double> = emptyMap(),
    val teammates: Map<String, Double> = emptyMap()
)

fun UsageStatistics.toApiTierStats(minElo: Int, maxElo: Int? = null): ApiTierUsageStats =
    ApiTierUsageStats(
        minElo = minElo,
        maxElo = maxElo,
        totalBattles = totalBattles,
        totalPokemon = totalPokemon,
        species = species.map { it.toApiEntry() }
    )

fun PokemonUsageStats.toApiEntry(): ApiPokemonUsageEntry = ApiPokemonUsageEntry(
    name = name,
    usagePercent = usagePercent,
    count = count,
    winRate = winRate,
    abilities = abilities,
    items = items,
    moves = moves,
    natures = natures,
    evSpreads = evSpreads,
    teammates = teammates
)

// ============================================================
// Leaderboard Payload (v2.0.29: expanded player data)
// ============================================================

@Serializable
data class ApiLeaderboardPayload(
    val serverId: String,
    val seasonName: String,
    val timestamp: String,
    val formats: Map<String, ApiFormatLeaderboard>
)

@Serializable
data class ApiFormatLeaderboard(
    val format: String,
    val players: List<ApiLeaderboardPlayerEntry>
)

@Serializable
data class ApiLeaderboardPlayerEntry(
    val rank: Int,
    val uuid: String,
    val playerName: String,
    val elo: Int,
    val tier: String,
    val wins: Int,
    val losses: Int,
    val matches: Int,
    val winRate: Double,
    val currentStreak: Int,
    val bestStreak: Int
)

fun FormatStats.toApiLeaderboardEntry(rank: Int, playerName: String): ApiLeaderboardPlayerEntry =
    ApiLeaderboardPlayerEntry(
        rank = rank,
        uuid = uuid.toString(),
        playerName = playerName,
        elo = elo,
        tier = tier.name,
        wins = wins,
        losses = matches - wins,
        matches = matches,
        winRate = if (matches > 0) wins.toDouble() / matches * 100 else 0.0,
        currentStreak = currentStreak,
        bestStreak = bestStreak
    )

// ============================================================
// Battle Replay Payload (Cobblemon battleLog integration)
// ============================================================

@Serializable
data class ApiBattleReplayPayload(
    val matchId: String,
    val serverId: String,
    val seasonName: String,
    val format: String,
    val timestamp: String,
    val turnCount: Int,
    val players: List<ApiReplayPlayer>,
    val battleLog: List<String>,
    val endReason: String
)

@Serializable
data class ApiReplayPlayer(
    val uuid: String,
    val playerName: String,
    val team: List<String>,
    val isWinner: Boolean
)

// ============================================================
// Match Result Payload (individual match history)
// ============================================================

@Serializable
data class ApiMatchResultPayload(
    val matchId: String,
    val serverId: String,
    val seasonName: String,
    val format: String,
    val matchType: String,
    val timestamp: String,
    val durationSeconds: Long,
    val endReason: String,
    val players: List<ApiMatchPlayer>
)

@Serializable
data class ApiMatchPlayer(
    val uuid: String,
    val playerName: String,
    val eloBefore: Int,
    val eloAfter: Int,
    val eloChange: Int,
    val team: List<ApiMatchPokemon>,
    val isWinner: Boolean,
    val faintedCount: Int
)

@Serializable
data class ApiMatchPokemon(
    val species: String,
    val ability: String,
    val item: String,
    val moves: List<String>,
    val nature: String,
    val evSpread: String
)

fun BattlePokemonSnapshot.toApiMatchPokemon(): ApiMatchPokemon = ApiMatchPokemon(
    species = species,
    ability = ability,
    item = item,
    moves = moves,
    nature = nature,
    evSpread = evSpread
)
