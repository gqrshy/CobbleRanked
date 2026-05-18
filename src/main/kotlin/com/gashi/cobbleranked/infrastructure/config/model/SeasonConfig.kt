package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

@Serializable
data class SeasonConfig(
    val checkIntervalMinutes: Int = 1,
    /** Server timezone in IANA format (e.g., "Asia/Tokyo", "America/New_York", "UTC") */
    val timezone: String = "Asia/Tokyo",
    val schedule: List<ScheduledSeason> = listOf(
        ScheduledSeason(
            name = "Sample Season",
            startDate = "2025-01-01",
            endDate = "2030-12-31",
            preset = "default"
        )
    ),
    val onSeasonEnd: SeasonTransitionConfig = SeasonTransitionConfig(),
    val offSeason: OffSeasonConfig = OffSeasonConfig(),
    val archive: ArchiveConfig = ArchiveConfig(),
    val announcements: AnnouncementConfig = AnnouncementConfig()
) {
    /** Get the ZoneId for this timezone setting. Falls back to system default if invalid. */
    fun getZoneId(): ZoneId = try {
        ZoneId.of(timezone)
    } catch (e: Exception) {
        org.slf4j.LoggerFactory.getLogger(SeasonConfig::class.java)
            .warn("Invalid timezone '{}' in config, falling back to system default ({})", timezone, ZoneId.systemDefault())
        ZoneId.systemDefault()
    }

    /** Get current time in the configured timezone */
    fun now(): ZonedDateTime = ZonedDateTime.now(getZoneId())

    /**
     * Check for overlapping seasons in the schedule.
     * Returns list of overlapping season pairs.
     */
    fun findOverlappingSeasons(): List<Pair<ScheduledSeason, ScheduledSeason>> {
        val overlaps = mutableListOf<Pair<ScheduledSeason, ScheduledSeason>>()
        val zoneId = getZoneId()
        for (i in schedule.indices) {
            for (j in i + 1 until schedule.size) {
                val a = schedule[i]
                val b = schedule[j]
                if (a.overlapsWith(b, zoneId)) {
                    overlaps.add(a to b)
                }
            }
        }
        return overlaps
    }
}

@Serializable
data class ScheduledSeason(
    val name: String,
    /** Start date/time. Supports "YYYY-MM-DD" or "YYYY-MM-DD HH:mm:ss" format */
    val startDate: String,
    /** End date/time. Supports "YYYY-MM-DD" or "YYYY-MM-DD HH:mm:ss" format */
    val endDate: String,
    val preset: String = "default"
) {
    companion object {
        private val DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    }

    /** Parse start as ZonedDateTime (supports both date-only and datetime formats) */
    fun getStartDateTime(zoneId: ZoneId): ZonedDateTime {
        return parseDateTime(startDate, zoneId, isStart = true)
    }

    /** Parse end as ZonedDateTime (supports both date-only and datetime formats) */
    fun getEndDateTime(zoneId: ZoneId): ZonedDateTime {
        return parseDateTime(endDate, zoneId, isStart = false)
    }

    /** Legacy method for backward compatibility - returns LocalDate from start */
    fun getStartDate(): LocalDate = try {
        LocalDate.parse(startDate.substringBefore(" "))
    } catch (e: Exception) {
        LocalDate.parse(startDate)
    }

    /** Legacy method for backward compatibility - returns LocalDate from end */
    fun getEndDate(): LocalDate = try {
        LocalDate.parse(endDate.substringBefore(" "))
    } catch (e: Exception) {
        LocalDate.parse(endDate)
    }

    private fun parseDateTime(value: String, zoneId: ZoneId, isStart: Boolean): ZonedDateTime {
        return try {
            val local = LocalDateTime.parse(value, DATE_TIME_FORMATTER)
            local.atZone(zoneId)
        } catch (e: DateTimeParseException) {
            val dateOnly = value.substringBefore(" ")
            val date = LocalDate.parse(dateOnly, DATE_FORMATTER)
            if (isStart) {
                date.atStartOfDay(zoneId)
            } else {
                date.atTime(23, 59, 59).atZone(zoneId)
            }
        }
    }

    fun isActive(now: LocalDate = LocalDate.now()): Boolean =
        !now.isBefore(getStartDate()) && !now.isAfter(getEndDate())

    /** Check if active using full datetime with timezone */
    fun isActiveAt(now: ZonedDateTime, zoneId: ZoneId): Boolean {
        val start = getStartDateTime(zoneId)
        val end = getEndDateTime(zoneId)
        return !now.isBefore(start) && !now.isAfter(end)
    }

    fun hasEnded(now: LocalDate = LocalDate.now()): Boolean =
        now.isAfter(getEndDate())

    /** Check if ended using full datetime with timezone */
    fun hasEndedAt(now: ZonedDateTime, zoneId: ZoneId): Boolean =
        now.isAfter(getEndDateTime(zoneId))

    fun hasNotStarted(now: LocalDate = LocalDate.now()): Boolean =
        now.isBefore(getStartDate())

    /** Check if not started using full datetime with timezone */
    fun hasNotStartedAt(now: ZonedDateTime, zoneId: ZoneId): Boolean =
        now.isBefore(getStartDateTime(zoneId))

    fun overlapsWith(other: ScheduledSeason): Boolean {
        val thisStart = getStartDate()
        val thisEnd = getEndDate()
        val otherStart = other.getStartDate()
        val otherEnd = other.getEndDate()
        return !thisEnd.isBefore(otherStart) && !otherEnd.isBefore(thisStart)
    }

    /** Check overlap using full datetime with timezone */
    fun overlapsWith(other: ScheduledSeason, zoneId: ZoneId): Boolean {
        val thisStart = getStartDateTime(zoneId)
        val thisEnd = getEndDateTime(zoneId)
        val otherStart = other.getStartDateTime(zoneId)
        val otherEnd = other.getEndDateTime(zoneId)
        return !thisEnd.isBefore(otherStart) && !otherEnd.isBefore(thisStart)
    }
}

@Serializable
data class SeasonTransitionConfig(
    val resetElo: Boolean = false,
    val softResetElo: Boolean = true,
    val softResetFactor: Double = 0.5,
    val resetWinLoss: Boolean = true,
    val resetStreak: Boolean = true,
    val resetRankRewards: Boolean = true
)

@Serializable
data class OffSeasonConfig(
    val allowCasual: Boolean = true,
    val allowRankedView: Boolean = true
)

@Serializable
data class ArchiveConfig(
    val enabled: Boolean = true,
    val keepAllPlayers: Boolean = false,
    val topPlayersCount: Int = 100,
    val includeStatistics: Boolean = true
)

@Serializable
data class AnnouncementConfig(
    val enabled: Boolean = true,
    val intervalMinutes: Int = 30,
    val showRemainingDays: Boolean = true
)
