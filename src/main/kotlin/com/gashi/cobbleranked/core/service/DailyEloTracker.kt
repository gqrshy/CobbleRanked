package com.gashi.cobbleranked.core.service

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks daily ELO gain per player per format.
 * Resets automatically when the date changes (using configured timezone).
 */
object DailyEloTracker {
    private data class TrackerKey(val uuid: UUID, val format: BattleFormat, val date: LocalDate)
    private val gains = ConcurrentHashMap<TrackerKey, Int>()

    private fun getToday(): LocalDate {
        val zoneId = ZoneId.of(ServiceLocator.config.main.timezone)
        return LocalDate.now(zoneId)
    }

    /**
     * Remove entries from previous dates to prevent memory leak.
     */
    fun cleanup() {
        val today = getToday()
        gains.keys.removeIf { it.date != today }
    }

    /**
     * Record a gain and return the actual (possibly capped) gain.
     * Atomic: the recorded gain won't exceed the daily limit.
     */
    fun recordGain(uuid: UUID, format: BattleFormat, requestedGain: Int): Int {
        val limit = ServiceLocator.config.battle.dailyLimits.eloGainLimit
        if (limit <= 0 || requestedGain <= 0) return requestedGain

        var actualGain = requestedGain
        gains.compute(TrackerKey(uuid, format, getToday())) { _, current ->
            val currentGain = current ?: 0
            val remaining = limit - currentGain
            actualGain = if (remaining <= 0) 0 else minOf(requestedGain, remaining)
            currentGain + actualGain
        }
        return actualGain
    }
}
