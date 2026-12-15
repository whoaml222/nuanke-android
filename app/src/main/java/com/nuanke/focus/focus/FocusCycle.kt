package com.nuanke.focus.focus

import com.nuanke.focus.data.FocusPhase
import com.nuanke.focus.data.FocusState

enum class FocusCycleEvent {
    FOCUS_ENDED_FOR_BREAK,
    FOCUS_STARTED,
    SESSION_COMPLETED,
    NONE,
}

data class FocusCycleTransition(
    val state: FocusState,
    val event: FocusCycleEvent,
    val completedFocusMillis: Long = 0,
)

/** Each completed period carries its own end so late wakeups can span calendar days. */
data class FocusPeriod(val end: Long, val millis: Long, val completed: Boolean)

data class FocusProgress(
    val state: FocusState,
    val periods: List<FocusPeriod>,
    val event: FocusCycleEvent,
)

object FocusCycle {
    /** Move exactly one phase, keeping its scheduled boundary even if the process woke up late. */
    fun advance(state: FocusState, nowEpochMillis: Long): FocusCycleTransition {
        if (!state.running || nowEpochMillis < state.phaseEndsAtEpochMillis) {
            return FocusCycleTransition(state, FocusCycleEvent.NONE)
        }
        val boundary = state.phaseEndsAtEpochMillis.takeIf { it > 0 } ?: nowEpochMillis
        return when (state.phase) {
            FocusPhase.FOCUS -> {
                val elapsed = state.focusMinutes.coerceIn(1, 180) * 60_000L
                if (state.currentRound >= state.totalRounds) {
                    FocusCycleTransition(
                        state.copy(running = false, phase = FocusPhase.COMPLETED, phaseEndsAtEpochMillis = boundary),
                        FocusCycleEvent.SESSION_COMPLETED, elapsed,
                    )
                } else {
                    FocusCycleTransition(
                        state.copy(phase = FocusPhase.BREAK,
                            phaseEndsAtEpochMillis = boundary + state.breakMinutes.coerceIn(1, 60) * 60_000L),
                        FocusCycleEvent.FOCUS_ENDED_FOR_BREAK, elapsed,
                    )
                }
            }
            FocusPhase.BREAK -> FocusCycleTransition(
                state.copy(phase = FocusPhase.FOCUS, currentRound = state.currentRound + 1,
                    phaseEndsAtEpochMillis = boundary + state.focusMinutes.coerceIn(1, 180) * 60_000L),
                FocusCycleEvent.FOCUS_STARTED,
            )
            FocusPhase.COMPLETED -> FocusCycleTransition(state.copy(running = false), FocusCycleEvent.NONE)
        }
    }

    /** Catch up all elapsed phases atomically. Only the final transition may alert. */
    fun progress(initial: FocusState, now: Long, stop: Boolean = false): FocusProgress {
        if (!initial.running) return FocusProgress(initial, emptyList(), FocusCycleEvent.NONE)
        if (initial.totalRounds !in 1..12 || initial.currentRound !in 1..initial.totalRounds ||
            initial.phaseEndsAtEpochMillis <= 0 || initial.phase == FocusPhase.COMPLETED
        ) return FocusProgress(initial.copy(running = false, phase = FocusPhase.COMPLETED), emptyList(), FocusCycleEvent.NONE)
        var state = initial
        val periods = mutableListOf<FocusPeriod>()
        var event = FocusCycleEvent.NONE
        while (state.running && state.phaseEndsAtEpochMillis <= now) {
            val transition = advance(state, now)
            if (transition.completedFocusMillis > 0) {
                periods += FocusPeriod(state.phaseEndsAtEpochMillis, transition.completedFocusMillis, true)
            }
            state = transition.state
            event = transition.event
        }
        if (stop && state.running) {
            if (state.phase == FocusPhase.FOCUS) {
                val duration = state.focusMinutes.coerceIn(1, 180) * 60_000L
                val partial = (duration - (state.phaseEndsAtEpochMillis - now)).coerceIn(0, duration)
                if (partial > 0) periods += FocusPeriod(now, partial, false)
            }
            state = state.copy(running = false, phase = FocusPhase.COMPLETED, phaseEndsAtEpochMillis = now)
            event = FocusCycleEvent.NONE
        }
        return FocusProgress(state, periods, event)
    }
}
