package com.gashi.cobbleranked.infrastructure.config.model

import com.gashi.cobbleranked.core.model.mission.MissionDefinition
import com.gashi.cobbleranked.core.model.mission.MissionEntry
import kotlinx.serialization.Serializable

/**
 * Mission config - supports both new user-friendly format and legacy format.
 * Ranked milestones are configured in RewardConfig.
 */
@Serializable
data class MissionConfig(
    val enabled: Boolean = false,
    val dailyResetTime: String = "00:00",
    val weeklyResetDay: String = "MONDAY",
    val weeklyResetTime: String = "00:00",
    @Deprecated(message = "Use global timezone in config.yaml instead", ReplaceWith("ServiceLocator.config.main.timezone"))
    val dailyResetTimezone: String? = null,
    @Deprecated(message = "Use global timezone in config.yaml instead", ReplaceWith("ServiceLocator.config.main.timezone"))
    val weeklyResetTimezone: String? = null,
    val autoClaim: Boolean = false,
    val announceCompletion: Boolean = false,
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

    /** Resolve weekly missions from new format, falling back to legacy format */
    fun resolvedWeeklyMissions(): List<MissionDefinition> {
        if (weekly.isNotEmpty()) {
            return weekly.map { (key, entry) -> entry.toDefinition("weekly", key) }
        }
        return weeklyMissions
    }
}
