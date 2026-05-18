package com.gashi.cobbleranked.core.service

import kotlin.math.*

/**
 * Glicko-2 rating system implementation.
 * Based on: http://www.glicko.net/glicko/glicko2.pdf
 */
object Glicko2Service {
    private const val SCALE = 173.7178
    private const val CONVERGENCE_TOLERANCE = 0.000001
    private const val MAX_ITERATIONS = 100
    private const val MIN_VARIANCE = 0.0001

    const val DEFAULT_RATING = 1500.0
    var defaultRD = 350.0
        private set
    var defaultVolatility = 0.06
        private set

    var systemConstant = 0.5
    var rdDecayDays = 30
    var maxRatingChange = 50

    fun initializeDefaults(rd: Double, volatility: Double, maxChange: Int = 50) {
        defaultRD = rd
        defaultVolatility = volatility
        maxRatingChange = maxChange
    }

    data class Rating(
        val rating: Double = DEFAULT_RATING,
        val rd: Double = defaultRD,
        val volatility: Double = defaultVolatility
    )

    data class RatingChange(
        val newRating: Rating,
        val displayChange: Int
    )

    /**
     * Calculate new ratings after a match.
     * @return Pair of (winner change, loser change)
     */
    fun calculate(winner: Rating, loser: Rating): Pair<RatingChange, RatingChange> {
        val winnerGlicko = toGlicko2Scale(winner)
        val loserGlicko = toGlicko2Scale(loser)

        val updatedWinner = updateRating(winnerGlicko, loserGlicko, 1.0)
        val updatedLoser = updateRating(loserGlicko, winnerGlicko, 0.0)

        val newWinner = fromGlicko2Scale(updatedWinner)
        val newLoser = fromGlicko2Scale(updatedLoser)

        val rawWinnerChange = (newWinner.rating - winner.rating).roundToInt()
        val rawLoserChange = (newLoser.rating - loser.rating).roundToInt()

        val cappedWinnerChange = rawWinnerChange.coerceIn(-maxRatingChange, maxRatingChange)
        val cappedLoserChange = rawLoserChange.coerceIn(-maxRatingChange, maxRatingChange)

        val finalWinner = if (cappedWinnerChange != rawWinnerChange) {
            newWinner.copy(rating = winner.rating + cappedWinnerChange)
        } else newWinner

        val finalLoser = if (cappedLoserChange != rawLoserChange) {
            newLoser.copy(rating = loser.rating + cappedLoserChange)
        } else newLoser

        return Pair(
            RatingChange(finalWinner, cappedWinnerChange),
            RatingChange(finalLoser, cappedLoserChange)
        )
    }

    /**
     * Apply RD decay for inactive players.
     */
    fun decayRD(rating: Rating, daysSinceLastMatch: Int): Rating {
        if (rdDecayDays <= 0 || daysSinceLastMatch < rdDecayDays) return rating

        val glicko = toGlicko2Scale(rating)
        val periods = daysSinceLastMatch / rdDecayDays

        var newRD = glicko.rd
        repeat(periods) {
            newRD = sqrt(newRD.pow(2) + glicko.volatility.pow(2))
        }

        val maxRD = defaultRD / SCALE
        newRD = newRD.coerceAtMost(maxRD)

        return rating.copy(rd = newRD * SCALE)
    }

    private fun toGlicko2Scale(rating: Rating) = Glicko2Rating(
        rating = (rating.rating - 1500.0) / SCALE,
        rd = rating.rd / SCALE,
        volatility = rating.volatility
    )

    private fun fromGlicko2Scale(glicko: Glicko2Rating) = Rating(
        rating = glicko.rating * SCALE + 1500.0,
        rd = glicko.rd * SCALE,
        volatility = glicko.volatility
    )

    private fun updateRating(player: Glicko2Rating, opponent: Glicko2Rating, score: Double): Glicko2Rating {
        val v = computeVariance(player, opponent)
        val delta = computeDelta(player, opponent, score, v)
        val newVolatility = computeNewVolatility(player, delta, v)

        val rdStar = sqrt(player.rd.pow(2) + newVolatility.pow(2))
        val rdPrime = 1.0 / sqrt(1.0 / rdStar.pow(2) + 1.0 / v)
        val ratingPrime = player.rating + rdPrime.pow(2) * g(opponent.rd) * (score - expectedScore(player, opponent))

        return Glicko2Rating(ratingPrime, rdPrime, newVolatility)
    }

    private fun computeVariance(player: Glicko2Rating, opponent: Glicko2Rating): Double {
        val gVal = g(opponent.rd)
        val expected = expectedScore(player, opponent)
        val denominator = gVal.pow(2) * expected * (1.0 - expected)
        return if (denominator < MIN_VARIANCE) 1.0 / MIN_VARIANCE else 1.0 / denominator
    }

    private fun computeDelta(player: Glicko2Rating, opponent: Glicko2Rating, score: Double, variance: Double): Double {
        return variance * g(opponent.rd) * (score - expectedScore(player, opponent))
    }

    private fun computeNewVolatility(player: Glicko2Rating, delta: Double, variance: Double): Double {
        val phi = player.rd
        val sigma = player.volatility
        val tau = systemConstant

        val a = ln(sigma.pow(2))
        val deltaSq = delta.pow(2)
        val phiSq = phi.pow(2)

        fun f(x: Double): Double {
            val ex = exp(x)
            val num1 = ex * (deltaSq - phiSq - variance - ex)
            val den1 = 2.0 * (phiSq + variance + ex).pow(2)
            val num2 = x - a
            val den2 = tau.pow(2)
            return num1 / den1 - num2 / den2
        }

        var A = a
        var B = if (deltaSq > phiSq + variance) {
            ln(deltaSq - phiSq - variance)
        } else {
            var k = 1.0
            while (f(a - k * tau) < 0) k++
            a - k * tau
        }

        var fA = f(A)
        var fB = f(B)

        var iterations = 0
        while (abs(B - A) > CONVERGENCE_TOLERANCE && iterations < MAX_ITERATIONS) {
            val denominator = fB - fA
            val C = if (abs(denominator) < 1e-10) (A + B) / 2.0 else A + (A - B) * fA / denominator
            val fC = f(C)

            if (fC * fB < 0) {
                A = B
                fA = fB
            } else {
                fA /= 2.0
            }
            B = C
            fB = fC
            iterations++
        }

        return exp(A / 2.0)
    }

    private fun g(rd: Double) = 1.0 / sqrt(1.0 + 3.0 * rd.pow(2) / PI.pow(2))

    private fun expectedScore(player: Glicko2Rating, opponent: Glicko2Rating) =
        1.0 / (1.0 + exp(-g(opponent.rd) * (player.rating - opponent.rating)))

    private data class Glicko2Rating(val rating: Double, val rd: Double, val volatility: Double)
}
