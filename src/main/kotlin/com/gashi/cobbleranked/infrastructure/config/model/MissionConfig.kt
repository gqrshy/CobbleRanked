package com.gashi.cobbleranked.infrastructure.config.model

import com.gashi.cobbleranked.core.model.mission.MissionDefinition
import com.gashi.cobbleranked.core.model.mission.MissionEntry
import com.gashi.cobbleranked.core.model.mission.MissionMatchType
import kotlinx.serialization.Serializable

@Serializable
data class MissionConfig(
    val enabled: Boolean = false,
    val dailyResetTime: String = "00:00",
    val weeklyResetDay: String = "MONDAY",
    val weeklyResetTime: String = "00:00",
    val autoClaim: Boolean = false,
    val announceCompletion: Boolean = false,
    // Default match type a mission counts; individual missions may override it.
    val matchType: MissionMatchType = MissionMatchType.CASUAL,
    val daily: Map<String, MissionEntry> = emptyMap(),
    val weekly: Map<String, MissionEntry> = emptyMap(),
    val dailyMissions: List<MissionDefinition> = emptyList(),
    val weeklyMissions: List<MissionDefinition> = emptyList()
) {
    companion object {
        fun default() = MissionConfig()
    }

    fun resolvedDailyMissions(): List<MissionDefinition> {
        if (daily.isNotEmpty()) {
            return daily.map { (key, entry) -> entry.toDefinition("daily", key) }
        }
        return dailyMissions
    }

    fun resolvedWeeklyMissions(): List<MissionDefinition> {
        if (weekly.isNotEmpty()) {
            return weekly.map { (key, entry) -> entry.toDefinition("weekly", key) }
        }
        return weeklyMissions
    }
}
