package com.nuanke.focus.domain

/** Only selected packages survive filtering. A null package is a different, unrestricted app. */
internal data class AppTransition(val time: Long, val pkg: String?, val resumed: Boolean)
internal data class ForegroundSample(
    val pkg: String?,
    val reentered: Boolean = false,
    val verifiedGap: Boolean = false,
    val entryMillis: Long = 0L,
    val observedAt: ObservationTime? = null,
)

/**
 * Android can deliver events late. Read overlapping windows, consume a timestamp only once
 * and act only on the final app. A pause during in-app navigation is not necessarily an exit.
 */
internal class ForegroundEvents {
    private var newest = -1L
    private val sameTime = mutableSetOf<AppTransition>()
    private var current: String? = null
    var pausedAt: Long? = null
        private set
    var firstExitAt: Long? = null
        private set
    var startedAt: Long? = null
        private set

    fun reset(since: Long) {
        current = null
        firstExitAt = null
        startedAt = null
        pausedAt = null
        newest = since
        sameTime.clear()
    }

    fun consume(events: List<AppTransition>, now: Long): ForegroundSample {
        val previous = current
        firstExitAt = null
        var left = false
        // UsageEvents are ordered by time, including the order of transitions at the same ms.
        for (event in events) {
            if (event.time < newest || event.time > now) continue
            if (event.time > newest) {
                newest = event.time
                sameTime.clear()
            }
            if (!sameTime.add(event)) continue
            if (event.resumed) {
                if (event.pkg != current || pausedAt?.let { event.time - it >= PAUSE_GRACE_MS } == true) {
                    if (!left && previous != null) firstExitAt = pausedAt ?: event.time
                    left = true
                    startedAt = event.time.takeIf { event.pkg != null }
                }
                current = event.pkg
                pausedAt = null
            } else if (current != null && current == event.pkg && pausedAt == null) {
                pausedAt = event.time
            }
        }
        if (pausedAt?.let { now - it >= PAUSE_GRACE_MS } == true) {
            if (!left && previous != null) firstExitAt = pausedAt
            current = null
            startedAt = null
            pausedAt = null
        }
        return ForegroundSample(current, previous != null && previous == current && left)
    }

    private companion object {
        const val PAUSE_GRACE_MS = 1_200L
    }
}
