package com.gashi.cobbleranked.core.service

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.RatingSystemType
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Unified Rating Service that supports multiple rating systems.
 * Returns Glicko2Service.RatingChange for compatibility with existing FormatStats.
 */
object RatingService {
    private val config get() = ServiceLocator.config.elo

    /**
     * Calculate rating changes for winner and loser
     * @return Pair of (winner change, loser change) as Glicko2Service.RatingChange
     */
    fun calculate(
        winnerRating: Glicko2Service.Rating,
        loserRating: Glicko2Service.Rating,
        winnerMatches: Int,
        loserMatches: Int,
        winnerCurrentStreak: Int = 0
    ): Pair<Glicko2Service.RatingChange, Glicko2Service.RatingChange> {
        return when (config.ratingSystem) {
            RatingSystemType.POKEMON_SHOWDOWN -> calculatePokemonShowdown(
                winnerRating, loserRating, winnerMatches, loserMatches, winnerCurrentStreak
            )
            RatingSystemType.GLICKO2 -> calculateGlicko2(
                winnerRating, loserRating
            )
        }
    }

    /**
     * Pokemon Showdown style Elo calculation.
     * Uses standard Elo formula with K-factor adjustments.
     * RD and volatility are preserved but not used in calculation.
     */
    private fun calculatePokemonShowdown(
        winnerRating: Glicko2Service.Rating,
        loserRating: Glicko2Service.Rating,
        winnerMatches: Int,
        loserMatches: Int,
        winnerCurrentStreak: Int = 0
    ): Pair<Glicko2Service.RatingChange, Glicko2Service.RatingChange> {
        val psConfig = config.pokemonShowdown
        val winnerElo = winnerRating.rating.roundToInt()
        val loserElo = loserRating.rating.roundToInt()

        val winnerK = getKFactor(winnerElo, winnerMatches, winnerCurrentStreak, psConfig)
        val loserK = getKFactor(loserElo, loserMatches, 0, psConfig)

        val expectedWinner = 1.0 / (1.0 + 10.0.pow((loserElo - winnerElo) / 400.0))
        val expectedLoser = 1.0 - expectedWinner

        var winnerChange = (winnerK * (1.0 - expectedWinner)).roundToInt()
        // High-end grind: once the winner is at/above the configured threshold, guarantee a
        // minimum gain per win. Pure Elo grants ~0 for beating much weaker opponents, which caps
        // the top far below a target like 5000; this lets the best (high winrate) climb by volume.
        // Below the threshold the ladder stays pure skill-based Elo. 0 = disabled.
        if (psConfig.minWinGain > 0 && winnerElo >= psConfig.minWinGainAboveElo) {
            winnerChange = max(winnerChange, psConfig.minWinGain)
        }

        var loserChange = (loserK * (0.0 - expectedLoser)).roundToInt()
        // Cap the damage of a single loss. Pure Elo makes an upset cost ~K points while the
        // matching win grants ~0 — a risk/reward ratio that makes strong players stop queueing.
        // loserChange is negative, so the cap is a lower bound.
        if (psConfig.maxLossPerMatch > 0) {
            loserChange = max(loserChange, -psConfig.maxLossPerMatch)
        }

        val winnerNewElo = max(winnerElo + winnerChange, config.floorElo)
        val loserNewElo = max(loserElo + loserChange, config.floorElo)
        val actualLoserChange = loserNewElo - loserElo

        return Pair(
            Glicko2Service.RatingChange(
                Glicko2Service.Rating(winnerNewElo.toDouble(), winnerRating.rd, winnerRating.volatility),
                winnerChange
            ),
            Glicko2Service.RatingChange(
                Glicko2Service.Rating(loserNewElo.toDouble(), loserRating.rd, loserRating.volatility),
                actualLoserChange
            )
        )
    }

    private fun getKFactor(elo: Int, gamesPlayed: Int, currentStreak: Int, psConfig: com.gashi.cobbleranked.infrastructure.config.model.PokemonShowdownSettings): Double {
        if (gamesPlayed < psConfig.newPlayerGames) {
            return psConfig.newPlayerKFactor.toDouble()
        }

        val baseK = psConfig.kFactorBands.firstOrNull { elo < it.maxElo }?.kFactor?.toDouble() ?: 12.0

        if (psConfig.streakBonus.enabled && currentStreak > 0) {
            return baseK + psConfig.streakBonus.getStreakBonus(currentStreak)
        }

        return baseK
    }

    /**
     * Glicko-2 calculation using existing Glicko2Service
     */
    private fun calculateGlicko2(
        winnerRating: Glicko2Service.Rating,
        loserRating: Glicko2Service.Rating
    ): Pair<Glicko2Service.RatingChange, Glicko2Service.RatingChange> {
        return Glicko2Service.calculate(winnerRating, loserRating)
    }

    /**
     * Get starting Elo for new players
     */
    fun getStartingElo(): Int = config.startingElo

    /**
     * Get floor Elo (minimum rating)
     */
    fun getFloorElo(): Int = config.floorElo
}
