package com.nuanke.focus.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundEventsTest {
    private val reader = ForegroundEvents()
    private fun resume(time: Long, pkg: String? = "video") = AppTransition(time, pkg, true)
    private fun pause(time: Long) = AppTransition(time, "video", false)
    private fun sample(now: Long, vararg events: AppTransition) = reader.consume(events.toList(), now)

    @Test fun `overlap does not replay a previous launch or reset ongoing sessions`() {
        val events = arrayOf(resume(10), resume(20, null), resume(30))
        assertEquals(ForegroundSample("video"), sample(40, *events))
        repeat(66) { assertEquals(ForegroundSample("video"), sample(50, *events)) }
        assertEquals(ForegroundSample("video"), sample(20_000))
    }

    @Test fun `latest app wins including quick home and reopen in one query`() {
        sample(10, resume(10))
        assertTrue(sample(40, resume(20, null), resume(30)).reentered)
        assertNull(sample(60, resume(50, "other"), resume(51, null)).pkg)
        assertNull(sample(100, resume(50)).pkg)
    }

    @Test fun `pause within an app tolerates navigation but eventually clears stale foreground`() {
        sample(10, resume(8))
        assertEquals("video", sample(1_000, pause(15)).pkg)
        assertEquals(ForegroundSample("video"), sample(1_200, pause(15), resume(80)))
        assertEquals("video", sample(1_500, pause(1_300)).pkg)
        assertNull(sample(2_500).pkg)
    }

    @Test fun `a long pause inside one query cannot masquerade as a continuous visit`() {
        sample(1, resume(1))
        val current = sample(20_000, pause(200), pause(300), resume(19_500))
        assertTrue(current.reentered)
        assertEquals(200L, reader.firstExitAt)
        assertEquals(19_500L, reader.startedAt)
    }

    @Test fun `late pause from another app and equal timestamps do not cancel new foreground`() {
        assertEquals("next", sample(8, resume(5), resume(7, "next"), pause(7)).pkg)
        assertEquals("next", sample(9, resume(7, "next"), pause(7)).pkg)
        assertNull(sample(10, resume(7, null)).pkg)
    }

    @Test fun `lock and time changes discard stale events even on a fresh initial read`() {
        sample(15, resume(10))
        reader.reset(30)
        assertNull(sample(40, resume(10), resume(29)).pkg)
        assertEquals("video", sample(41, resume(30)).pkg)
        reader.reset(2)
        assertNull(sample(3, resume(30)).pkg)
        assertEquals("next", sample(5, resume(4, "next")).pkg)
    }
}
