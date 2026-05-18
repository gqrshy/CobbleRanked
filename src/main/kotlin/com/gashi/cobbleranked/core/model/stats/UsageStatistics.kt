package com.gashi.cobbleranked.core.model.stats

import kotlinx.serialization.Serializable

@Serializable
data class UsageStatistics(
    val totalBattles: Int,
    val totalPokemon: Int,
    val species: List<PokemonUsageStats>
)

@Serializable
data class PokemonUsageStats(
    val name: String,
    val usagePercent: Double,
    val count: Int,
    val winRate: Double = 0.0,
    val abilities: Map<String, Double>,
    val items: Map<String, Double>,
    val moves: Map<String, Double>,
    val natures: Map<String, Double>,
    val evSpreads: Map<String, Double>,
    val teammates: Map<String, Double>
)
