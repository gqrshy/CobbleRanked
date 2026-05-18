package com.gashi.cobbleranked.core.model.player

import com.gashi.cobbleranked.ServiceLocator

enum class RankTier(
    val displayName: String,
    val minElo: Int
) {
    POKEBALL("Poké Ball", 0),
    GREATBALL("Great Ball", 1300),
    ULTRABALL("Ultra Ball", 1500),
    MASTERBALL("Master Ball", 1700),
    BEASTBALL("Beast Ball", 1900),
    CHERISH("Cherish Ball", 2100);

    companion object {
        fun fromElo(elo: Int): RankTier {
            val configTiers = ServiceLocator.config.elo.rankTiers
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
