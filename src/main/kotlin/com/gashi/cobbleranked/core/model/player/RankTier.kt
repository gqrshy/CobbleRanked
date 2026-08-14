package com.gashi.cobbleranked.core.model.player

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.RankTierData
import com.gashi.cobbleranked.infrastructure.config.model.RatingSystemType

enum class RankTier(
    private val defaultDisplayName: String,
    val minElo: Int
) {
    POKEBALL("Poké Ball", 0),
    GREATBALL("Great Ball", 1200),
    ULTRABALL("Ultra Ball", 1400),
    MASTERBALL("Master Ball", 1600),
    BEASTBALL("Beast Ball", 1800),
    CHERISH("Cherish Ball", 2000);

    val displayName: String
        get() = configTiers()
            .firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?.displayName
            ?.takeIf { it.isNotBlank() }
            ?: defaultDisplayName

    companion object {
        private fun configTiers(): List<RankTierData> {
            val elo = ServiceLocator.config.elo
            return when (elo.ratingSystem) {
                RatingSystemType.POKEMON_SHOWDOWN -> elo.rankTiers
                RatingSystemType.GLICKO2 -> elo.glicko2RankTiers.ifEmpty { elo.rankTiers }
            }
        }

        fun fromElo(elo: Int): RankTier {
            val configTiers = configTiers()
            if (configTiers.isNotEmpty()) {
                return configTiers
                    .sortedByDescending { it.minElo }
                    .firstOrNull { elo >= it.minElo }
                    ?.let { tierData ->
                        entries.find { it.name.equals(tierData.name, ignoreCase = true) }
                    } ?: POKEBALL
            }
            return entries.lastOrNull { elo >= it.minElo } ?: POKEBALL
        }
    }
}
