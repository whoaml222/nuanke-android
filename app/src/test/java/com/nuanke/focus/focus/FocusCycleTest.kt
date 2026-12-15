package com.nuanke.focus.focus

import com.nuanke.focus.data.FocusPhase
import com.nuanke.focus.data.FocusState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class FocusCycleTest {
    @Test
    fun `completed focus round enters break and records its duration`() {
        val transition = FocusCycle.advance(
            state = runningState(phase = FocusPhase.FOCUS, currentRound = 1, totalRounds = 3),
            nowEpochMillis = 1_000L,
        )

        assertEquals(FocusCycleEvent.FOCUS_ENDED_FOR_BREAK, transition.event)
        assertEquals(FocusPhase.BREAK, transition.state.phase)
        assertEquals(301_000L, transition.state.phaseEndsAtEpochMillis)
        assertEquals(25 * 60_000L, transition.completedFocusMillis)
        assertTrue(transition.state.running)
    }

    @Test
    fun `completed break starts the next focus round`() {
        val transition = FocusCycle.advance(
            state = runningState(phase = FocusPhase.BREAK, currentRound = 2, totalRounds = 4),
            nowEpochMillis = 2_000L,
        )

        assertEquals(FocusCycleEvent.FOCUS_STARTED, transition.event)
        assertEquals(FocusPhase.FOCUS, transition.state.phase)
        assertEquals(3, transition.state.currentRound)
        assertEquals(1_502_000L, transition.state.phaseEndsAtEpochMillis)
        assertEquals(0L, transition.completedFocusMillis)
    }

    @Test
    fun `final focus round completes the session without another break`() {
        val transition = FocusCycle.advance(
            state = runningState(phase = FocusPhase.FOCUS, currentRound = 4, totalRounds = 4),
            nowEpochMillis = 3_000L,
        )

        assertEquals(FocusCycleEvent.SESSION_COMPLETED, transition.event)
        assertEquals(FocusPhase.COMPLETED, transition.state.phase)
        assertEquals(3_000L, transition.state.phaseEndsAtEpochMillis)
        assertFalse(transition.state.running)
        assertEquals(25 * 60_000L, transition.completedFocusMillis)
    }

    @Test fun `late callbacks do not postpone the following phase`() {
        val focus = runningState(FocusPhase.FOCUS, 1, 2).copy(phaseEndsAtEpochMillis = 1_000_000L)
        val result = FocusCycle.progress(focus, 1_120_000L)
        assertEquals(1_300_000L, result.state.phaseEndsAtEpochMillis)
        assertEquals(FocusCycleEvent.FOCUS_ENDED_FOR_BREAK, result.event)
        assertEquals(listOf(FocusPeriod(1_000_000L, 1_500_000L, true)), result.periods)
        assertTrue(FocusCycle.progress(result.state, 1_120_000L).periods.isEmpty())
    }

    @Test fun `long sleep skips old alerts and completes without an extra break`() {
        val focus = runningState(FocusPhase.FOCUS, 1, 3).copy(phaseEndsAtEpochMillis = 2_000_000L)
        val result = FocusCycle.progress(focus, 10_000_000L)
        assertEquals(listOf(2_000_000L, 3_800_000L, 5_600_000L), result.periods.map { it.end })
        assertEquals(4_500_000L, result.periods.sumOf { it.millis })
        assertEquals(FocusCycleEvent.SESSION_COMPLETED, result.event)
        assertFalse(result.state.running)
        assertEquals(5_600_000L, result.state.phaseEndsAtEpochMillis)
        assertEquals(FocusCycleEvent.NONE, FocusCycle.progress(result.state, 10_000_001L).event)
    }

    @Test fun `manual stop after a missed break credits finished and partial focus only`() {
        val focus = runningState(FocusPhase.FOCUS, 1, 4).copy(phaseEndsAtEpochMillis = 2_000_000L)
        val result = FocusCycle.progress(focus, 2_480_000L, stop = true)
        assertFalse(result.state.running)
        assertEquals(listOf(FocusPeriod(2_000_000L, 1_500_000L, true), FocusPeriod(2_480_000L, 180_000L, false)), result.periods)
        assertEquals(FocusCycleEvent.NONE, result.event)
        assertEquals(1, FocusCycle.progress(focus, 2_000_000L, stop = true).periods.count { it.completed })
        assertEquals(1, FocusCycle.progress(focus, 2_120_000L, stop = true).periods.size)
    }

    @Test fun `invalid persisted cycles cannot generate work or loop`() {
        val invalid = runningState(FocusPhase.FOCUS, 1, Int.MAX_VALUE).copy(phaseEndsAtEpochMillis = 1)
        val result = FocusCycle.progress(invalid, 5_000_000L)
        assertFalse(result.state.running)
        assertNull(result.periods.firstOrNull())
    }

    private fun runningState(
        phase: FocusPhase,
        currentRound: Int,
        totalRounds: Int,
    ) = FocusState(
        running = true,
        phase = phase,
        focusMinutes = 25,
        breakMinutes = 5,
        currentRound = currentRound,
        totalRounds = totalRounds,
    )
}
