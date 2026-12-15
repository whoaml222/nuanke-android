package com.nuanke.focus.domain

import com.nuanke.focus.data.DayStats
import org.junit.Assert.assertEquals
import org.junit.Test

class ReviewWeekTest {
    @Test fun `seven real dates include rest days and use current data across years`() {
        val today = DayStats("2026-01-03", focusMillis = 80_000L)
        val week = ReviewWeek.days(today, listOf(
            today.copy(focusMillis = 1), DayStats("2026-01-04", focusMillis = 3),
            DayStats("2025-12-28", focusMillis = 60_000L), DayStats("2025-12-27", focusMillis = 4),
        ))
        assertEquals(7, week.size)
        assertEquals(today, week.first())
        assertEquals(DayStats("2026-01-02"), week[1])
        assertEquals("2025-12-28", week.last().date)
        assertEquals(140_000L, week.sumOf { it.focusMillis })
    }

    @Test fun `initial empty data never renders an empty date`() {
        val week = ReviewWeek.days(DayStats(""), emptyList())
        assertEquals(7, week.map { java.time.LocalDate.parse(it.date) }.distinct().size)
    }
}
