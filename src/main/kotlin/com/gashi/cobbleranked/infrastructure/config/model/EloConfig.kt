package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
enum class RatingSystemType {
    POKEMON_SHOWDOWN,
    GLICKO2
}

@Serializable
data class EloConfig(
    val ratingSystem: RatingSystemType = RatingSystemType.POKEMON_SHOWDOWN,
    val startingElo: Int = 1000,
    val floorElo: Int = 1000,
    val dailyEloGainLimit: Int? = null,
    val pokemonShowdown: PokemonShowdownSettings = PokemonShowdownSettings(),
    val glicko2: Glicko2Settings = Glicko2Settings(),
    val rankTiers: List<RankTierData> = defaultRankTiers(),
    val glicko2RankTiers: List<RankTierData> = defaultGlicko2RankTiers(),
    val eloDecay: EloDecayConfig = EloDecayConfig(),
    val draws: DrawSettings = DrawSettings()
)

@Serializable
data class PokemonShowdownSettings(
    val customKFactor: Boolean = false,
    val newPlayerGames: Int = 30,
    val newPlayerKFactor: Int = 50,
    val kFactorBands: List<KFactorBand> = defaultKFactorBands(),
    val streakBonus: StreakBonusSettings = StreakBonusSettings()
)

@Serializable
data class KFactorBand(
    val maxElo: Int,
    val kFactor: Int
)

private fun defaultKFactorBands(): List<KFactorBand> = listOf(
    KFactorBand(1500, 48),
    KFactorBand(1700, 36),
    KFactorBand(2000, 24),
    KFactorBand(2500, 18),
    KFactorBand(999999, 12)
)

@Serializable
data class Glicko2Settings(
    val startingRating: Int = 1500,
    val startingRD: Double = 150.0,
    val startingVolatility: Double = 0.06,
    val systemConstant: Double = 0.5,
    val rdDecayDays: Int = 30,
    val maxRatingChange: Int = 100
)

@Serializable
data class RankTierData(
    val name: String,
    val displayName: String,
    val minElo: Int
)

@Serializable
data class EloDecayConfig(
    val enabled: Boolean = false,
    val thresholdDays: Int = 7,
    val minimumElo: Int = 1500,
    val decayPerDay: Int = 10,
    val checkIntervalHours: Int = 6
)

@Serializable
data class DrawSettings(
    val applyRatingChange: Boolean = false
)

private fun defaultRankTiers(): List<RankTierData> = listOf(
    RankTierData("POKEBALL", "Poké Ball", 0),
    RankTierData("GREATBALL", "Great Ball", 1200),
    RankTierData("ULTRABALL", "Ultra Ball", 1400),
    RankTierData("MASTERBALL", "Master Ball", 1600),
    RankTierData("BEASTBALL", "Beast Ball", 1800),
    RankTierData("CHERISH", "Cherish Ball", 2000)
)

private fun defaultGlicko2RankTiers(): List<RankTierData> = listOf(
    RankTierData("POKEBALL", "Poké Ball", 0),
    RankTierData("GREATBALL", "Great Ball", 1410),
    RankTierData("ULTRABALL", "Ultra Ball", 1500),
    RankTierData("MASTERBALL", "Master Ball", 1675),
    RankTierData("BEASTBALL", "Beast Ball", 1850),
    RankTierData("CHERISH", "Cherish Ball", 2020)
)
