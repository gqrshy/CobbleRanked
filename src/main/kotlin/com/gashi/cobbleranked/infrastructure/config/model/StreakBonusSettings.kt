package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class StreakBonusSettings(
    val enabled: Boolean = false,
    val threshold3Wins: Int = 3,
    val threshold5Wins: Int = 5
) {
    fun getStreakBonus(currentStreak: Int): Double {
        return when {
            currentStreak >= threshold5Wins -> threshold5Wins.toDouble()
            currentStreak >= threshold3Wins -> threshold3Wins.toDouble()
            else -> 0.0
        }
    }
}
