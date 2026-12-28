package com.nuanke.focus.domain

internal fun usageLabel(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1_000
    return when {
        millis in 1..999 -> "不足 1 秒"
        seconds < 60 -> "$seconds 秒"
        seconds % 60 == 0L -> "${seconds / 60} 分钟"
        else -> "${seconds / 60} 分 ${seconds % 60} 秒"
    }
}

/** Count only observed, unlocked foreground time; preserve sub-second app switches. */
class UsageClock {
    private var lastElapsed = 0L
    private var initialized = false

    fun reset(nowElapsed: Long) { lastElapsed = nowElapsed; initialized = true }

    fun tick(nowElapsed: Long, interactive: Boolean, verifiedGap: Boolean = false): Long {
        if (!initialized) { reset(nowElapsed); return 0 }
        // A late pause may refer to a point before the last tick. Don't charge
        // that same slice again when a matching resume arrives.
        if (nowElapsed < lastElapsed) return 0
        val elapsed = nowElapsed - lastElapsed
        lastElapsed = nowElapsed
        // Only the event reader can establish uninterrupted use across a delayed poll.
        return if (interactive && (elapsed <= 5_000 || verifiedGap)) elapsed else 0
    }
}

/** The wall clock indexes UsageEvents. Only elapsed time measures a visit. */
internal data class ObservationTime(val wall: Long, val elapsed: Long, val uptime: Long) {
    fun covers(previous: ObservationTime): Boolean {
        val span = elapsed - previous.elapsed
        val wallSpan = wall - previous.wall
        val awakeSpan = uptime - previous.uptime
        return span in 0..MAX_GAP && wallSpan in 0..MAX_GAP && awakeSpan >= 0 &&
            kotlin.math.abs(wallSpan - span) <= 1_000 &&
            kotlin.math.abs(span - awakeSpan) <= 250
    }

    private companion object {
        const val MAX_GAP = 15 * 60_000L
    }
}
