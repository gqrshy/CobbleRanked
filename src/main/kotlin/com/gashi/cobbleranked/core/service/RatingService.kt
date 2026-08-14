package com.gashi.cobbleranked.core.service

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.RatingSystemType
import com.gashi.cobbleranked.privatecore.PrivateRatingEngine

object RatingService {
    private val config get() = ServiceLocator.config.elo

    fun calculate(
        winnerRating: Glicko2Service.Rating,
        loserRating: Glicko2Service.Rating,
        winnerMatches: Int,
        loserMatches: Int,
        winnerCurrentStreak: Int = 0,
    ): Pair<Glicko2Service.RatingChange, Glicko2Service.RatingChange> {
        return when (config.ratingSystem) {
            RatingSystemType.POKEMON_SHOWDOWN -> PrivateRatingEngine.calculateShowdown(
                winner = winnerRating.toPrivate(),
                loser = loserRating.toPrivate(),
                winnerMatches = winnerMatches,
                loserMatches = loserMatches,
                winnerCurrentStreak = winnerCurrentStreak,
                settings = showdownSettings(),
            ).toPublic()
            RatingSystemType.GLICKO2 -> Glicko2Service.calculate(winnerRating, loserRating)
        }
    }

    fun calculateDraw(
        rating1: Glicko2Service.Rating,
        rating2: Glicko2Service.Rating,
        matches1: Int,
        matches2: Int,
    ): Pair<Glicko2Service.RatingChange, Glicko2Service.RatingChange> {
        return when (config.ratingSystem) {
            RatingSystemType.POKEMON_SHOWDOWN -> PrivateRatingEngine.calculateShowdownDraw(
                player1 = rating1.toPrivate(),
                player2 = rating2.toPrivate(),
                matches1 = matches1,
                matches2 = matches2,
                settings = showdownSettings(),
            ).toPublic()
            RatingSystemType.GLICKO2 -> Glicko2Service.calculateDraw(rating1, rating2)
        }
    }

    fun getStartingElo(): Int = when (config.ratingSystem) {
        RatingSystemType.POKEMON_SHOWDOWN -> config.startingElo
        RatingSystemType.GLICKO2 -> config.glicko2.startingRating
    }

    fun getFloorElo(): Int = config.floorElo

    private fun showdownSettings(): PrivateRatingEngine.ShowdownSettings {
        val settings = config.pokemonShowdown
        return PrivateRatingEngine.ShowdownSettings(
            floorElo = config.floorElo,
            customKFactor = settings.customKFactor,
            newPlayerGames = settings.newPlayerGames,
            newPlayerKFactor = settings.newPlayerKFactor,
            kFactorBands = settings.kFactorBands.map {
                PrivateRatingEngine.KFactorBand(it.maxElo, it.kFactor)
            },
            streakBonusEnabled = settings.streakBonus.enabled,
            streakBonusThreeWins = settings.streakBonus.threshold3Wins,
            streakBonusFiveWins = settings.streakBonus.threshold5Wins,
        )
    }

    private fun Glicko2Service.Rating.toPrivate() =
        PrivateRatingEngine.Rating(rating, rd, volatility)

    private fun PrivateRatingEngine.Rating.toPublic() =
        Glicko2Service.Rating(rating, rd, volatility)

    private fun PrivateRatingEngine.RatingChange.toPublic() = Glicko2Service.RatingChange(
        newRating = newRating.toPublic(),
        displayChange = displayChange,
    )

    private fun Pair<PrivateRatingEngine.RatingChange, PrivateRatingEngine.RatingChange>.toPublic() =
        first.toPublic() to second.toPublic()
}
