package com.gashi.cobbleranked.core.service

import com.gashi.cobbleranked.privatecore.PrivateRatingEngine

object Glicko2Service {
    const val DEFAULT_RATING = 1500.0

    @Volatile
    var defaultRD = 350.0
        private set

    @Volatile
    var defaultVolatility = 0.06
        private set

    @Volatile
    var systemConstant = 0.5

    @Volatile
    var rdDecayDays = 30

    @Volatile
    var maxRatingChange = 50

    fun initializeDefaults(rd: Double, volatility: Double, maxChange: Int = 50) {
        defaultRD = rd
        defaultVolatility = volatility
        maxRatingChange = maxChange
    }

    data class Rating(
        val rating: Double = DEFAULT_RATING,
        val rd: Double = defaultRD,
        val volatility: Double = defaultVolatility,
    )

    data class RatingChange(
        val newRating: Rating,
        val displayChange: Int,
    )

    fun calculate(winner: Rating, loser: Rating): Pair<RatingChange, RatingChange> =
        PrivateRatingEngine.calculateGlicko2(winner.toPrivate(), loser.toPrivate(), settings()).toPublic()

    fun calculateDraw(player1: Rating, player2: Rating): Pair<RatingChange, RatingChange> =
        PrivateRatingEngine.calculateGlicko2Draw(player1.toPrivate(), player2.toPrivate(), settings()).toPublic()

    fun decayRD(rating: Rating, daysSinceLastMatch: Int): Rating =
        PrivateRatingEngine.decayRd(rating.toPrivate(), daysSinceLastMatch, settings()).toPublic()

    private fun settings() = PrivateRatingEngine.Glicko2Settings(
        defaultRd = defaultRD,
        systemConstant = systemConstant,
        rdDecayDays = rdDecayDays,
        maxRatingChange = maxRatingChange,
    )

    private fun Rating.toPrivate() = PrivateRatingEngine.Rating(rating, rd, volatility)

    private fun PrivateRatingEngine.Rating.toPublic() = Rating(rating, rd, volatility)

    private fun PrivateRatingEngine.RatingChange.toPublic() = RatingChange(
        newRating = newRating.toPublic(),
        displayChange = displayChange,
    )

    private fun Pair<PrivateRatingEngine.RatingChange, PrivateRatingEngine.RatingChange>.toPublic() =
        first.toPublic() to second.toPublic()
}
