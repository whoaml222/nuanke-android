package com.nuanke.focus.monitor

import android.app.usage.UsageEvents
import android.app.usage.UsageEventsQuery
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import com.nuanke.focus.domain.AppTransition

/** Called off the main thread. Never read event extras, class names, or UI content. */
internal class UsageReader(context: Context) {
    private val manager = context.getSystemService(UsageStatsManager::class.java)

    private var useRangeQuery = false
    private var nextCrossCheck = 0L

    fun read(since: Long, now: Long, selected: Set<String>): List<AppTransition>? {
        val begin = since.coerceIn(0L, now)
        // On newer Android versions prefer a type-filtered query. A device may return
        // no rows for that API even though the original range query has transitions.
        if (Build.VERSION.SDK_INT >= 35 && !useRangeQuery) {
            val filtered = try {
                manager.queryEvents(
                    UsageEventsQuery.Builder(begin, now + 1)
                        .setEventTypes(UsageEvents.Event.ACTIVITY_RESUMED, UsageEvents.Event.ACTIVITY_PAUSED,
                            UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.KEYGUARD_SHOWN)
                        .build()
                )?.let { transitions(it, selected) }
            } catch (denied: SecurityException) {
                throw denied
            } catch (_: RuntimeException) {
                null
            }
            if (filtered != null && (filtered.isNotEmpty() || now in (nextCrossCheck - 5_000) until nextCrossCheck)) {
                return filtered
            }
            nextCrossCheck = now + 5_000
            val compatible = manager.queryEvents(begin, now + 1)?.let { transitions(it, selected) }
            if (compatible != null && (filtered == null || compatible.isNotEmpty())) useRangeQuery = true
            return compatible ?: filtered
        }
        return manager.queryEvents(begin, now + 1)?.let { transitions(it, selected) }
    }

    @Suppress("DEPRECATION")
    private fun transitions(stream: UsageEvents, selected: Set<String>): List<AppTransition> {
        val event = UsageEvents.Event()
        return buildList {
            while (stream.getNextEvent(event)) {
                // API 28's MOVE_TO_FOREGROUND/BACKGROUND have the same values as RESUMED/PAUSED.
                val resumed = when (event.eventType) {
                    UsageEvents.Event.MOVE_TO_FOREGROUND -> true
                    UsageEvents.Event.MOVE_TO_BACKGROUND -> false
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.KEYGUARD_SHOWN -> {
                        // Break an open visit even if the screen broadcast arrived late.
                        add(AppTransition(event.timeStamp, null, true))
                        continue
                    }
                    else -> continue
                }
                val pkg = event.packageName?.takeIf { it in selected }
                if (resumed || pkg != null) add(AppTransition(event.timeStamp, pkg, resumed))
            }
        }
    }
}
