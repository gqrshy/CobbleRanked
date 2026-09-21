package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

/**
 * Rating system types.
 */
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
    val pokemonShowdown: PokemonShowdownSettings = PokemonShowdownSettings(),
    val glicko2: Glicko2Settings = Glicko2Settings(),
    val rankTiers: List<RankTierData> = defaultRankTiers(),
    val eloDecay: EloDecayConfig = EloDecayConfig()
)

@Serializable
data class PokemonShowdownSettings(
    val newPlayerGames: Int = 30,
    val newPlayerKFactor: Int = 50,
    val kFactorBands: List<KFactorBand> = defaultKFactorBands(),
    val streakBonus: StreakBonusSettings = StreakBonusSettings(),
    // Minimum ELO a victory grants once the winner is at/above `minWinGainAboveElo`. Pure Elo is
    // "relative" — beating a much weaker opponent grants ~0, so the top plateaus far below a
    // target like 5000. With minWinGain > 0, every win in the high-end band grants at least this
    // much, so high-winrate / high-volume players keep climbing. 0 = disabled (pure Elo).
    val minWinGain: Int = 0,
    // Only apply minWinGain when the winner's ELO is >= this. Keeps the lower/mid ladder pure
    // skill-based Elo, and turns the high end into a skill+grind climb toward the cap.
    val minWinGainAboveElo: Int = 0,
    // Maximum ELO a SINGLE loss can take away (absolute value). 0 = disabled (pure Elo).
    //
    // Why: pure Elo punishes an upset brutally and rewards the expected win with almost nothing.
    // A 1800 beating a 1200 gains ~1 point; losing to that same 1200 costs ~23. Mathematically
    // correct, but it is exactly what makes strong players stop queueing ("I risk 23 to win 1").
    // Capping the loss keeps the downside survivable without removing the sting entirely.
    //
    // NOTE: combined with minWinGain this makes the ladder NON-zero-sum (points are created, so
    // ratings inflate slowly over a season). That is a deliberate trade: engagement over pure
    // rating measurement. Set both to 0 for textbook Elo.
    val maxLossPerMatch: Int = 0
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
    val checkIntervalHours: Int = 6,
    @Deprecated(message = "Use top-level floorElo instead", ReplaceWith("ServiceLocator.config.elo.floorElo"))
    val floorElo: Int? = null
)

private fun defaultRankTiers(): List<RankTierData> = listOf(
    RankTierData("POKEBALL", "Poké Ball", 0),
    RankTierData("GREATBALL", "Great Ball", 1300),
    RankTierData("ULTRABALL", "Ultra Ball", 1500),
    RankTierData("MASTERBALL", "Master Ball", 1700),
    RankTierData("BEASTBALL", "Beast Ball", 1900),
    RankTierData("CHERISH", "Cherish Ball", 2100)
)
