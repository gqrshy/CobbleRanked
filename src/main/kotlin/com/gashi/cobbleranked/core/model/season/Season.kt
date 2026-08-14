package com.gashi.cobbleranked.core.model.season

import java.time.LocalDate
import java.time.temporal.ChronoUnit

data class Season(
    val id: Int,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val isActive: Boolean = true
) {
    fun getRemainingDays(): Int =
        ChronoUnit.DAYS.between(LocalDate.now(), endDate).toInt().coerceAtLeast(0)

    fun isEnded(): Boolean = LocalDate.now().isAfter(endDate)
}
