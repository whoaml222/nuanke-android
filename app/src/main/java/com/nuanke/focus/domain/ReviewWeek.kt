package com.nuanke.focus.domain

import com.nuanke.focus.data.DayStats
import java.time.LocalDate

object ReviewWeek {
    /** Seven calendar dates, including rest days, newest first. */
    fun days(today: DayStats, history: List<DayStats>): List<DayStats> {
        val end = today.date.takeIf(String::isNotBlank)?.let(LocalDate::parse) ?: LocalDate.now()
        val byDate = history.associateBy(DayStats::date) + (today.date to today)
        return List(7) { offset ->
            val date = end.minusDays(offset.toLong()).toString()
            byDate[date] ?: DayStats(date)
        }
    }
}
