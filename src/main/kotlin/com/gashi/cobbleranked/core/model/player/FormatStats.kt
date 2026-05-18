package com.gashi.cobbleranked.core.model.player

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.service.Glicko2Service
import java.util.UUID
import kotlin.math.roundToInt

data class FormatStats(
    val uuid: UUID,
    val format: BattleFormat,
    val seasonName: String,
    val elo: Int = DEFAULT_ELO,
    val highestElo: Int = DEFAULT_ELO,
    val rd: Double = Glicko2Service.defaultRD,
    val volatility: Double = Glicko2Service.defaultVolatility,
    val matches: Int = 0,
    val wins: Int = 0,
    val currentStreak: Int = 0,
    val bestStreak: Int = 0,
    val fleeCount: Int = 0,
    val lastMatchAt: Long? = null
) {
    companion object {
        const val DEFAULT_ELO = 1000
    }

    fun withWin(rating: Glicko2Service.Rating): FormatStats {
        val newElo = rating.rating.roundToInt()
        return copy(
            elo = newElo,
            highestElo = maxOf(highestElo, newElo),
            rd = rating.rd,
            volatility = rating.volatility,
            matches = matches + 1,
            wins = wins + 1,
            currentStreak = currentStreak + 1,
            bestStreak = maxOf(bestStreak, currentStreak + 1),
            lastMatchAt = System.currentTimeMillis()
        )
    }

    fun withLoss(rating: Glicko2Service.Rating): FormatStats = copy(
        elo = rating.rating.roundToInt(),
        rd = rating.rd,
        volatility = rating.volatility,
        matches = matches + 1,
        currentStreak = 0,
        lastMatchAt = System.currentTimeMillis()
    )

    fun withFlee(rating: Glicko2Service.Rating): FormatStats = copy(
        elo = rating.rating.roundToInt(),
        rd = rating.rd,
        volatility = rating.volatility,
        matches = matches + 1,
        currentStreak = 0,
        fleeCount = fleeCount + 1,
        lastMatchAt = System.currentTimeMillis()
    )

    fun toGlickoRating() = Glicko2Service.Rating(elo.toDouble(), rd, volatility)

    val tier: RankTier get() = RankTier.fromElo(elo)

    fun getTier(useHighestElo: Boolean): RankTier =
        RankTier.fromElo(if (useHighestElo) highestElo else elo)
}
