package com.nuanke.focus.monitor

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.nuanke.focus.NuankeApplication
import com.nuanke.focus.diagnostics.ServiceDiagnostics
import com.nuanke.focus.domain.usageLabel

/** A system delivery can resume a suspended process. Never restart a stopped
 * guard or alert solely on delivery. The single reader must recheck the screen. */
class GuardAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION || !GuardAccess.requested(context)) return
        val at = intent.getLongExtra(EXTRA_DUE, -1L)
        (context.applicationContext as? NuankeApplication)?.guardAlarm?.invoke(at)
    }

    companion object {
        internal const val ACTION = "com.nuanke.focus.CHECK_DUE"
        internal const val EXTRA_DUE = "due"
    }
}

internal class GuardDeadline(private val context: Context, private val check: () -> Unit) {
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private var due: Long? = null
    private var delivery: PendingIntent? = null
    private var listener: AlarmManager.OnAlarmListener? = null
    private var failedAt: Long? = null

    fun delivered(at: Long) {
        if (due != at) return
        val late = (SystemClock.elapsedRealtime() - at).coerceAtLeast(0)
        val via = if (delivery != null) "系统闹钟" else "进程内定时"
        cancel()
        ServiceDiagnostics.alarmDelivered(if (late >= 2_000) "$via 延迟 ${usageLabel(late)}" else "$via 已触发")
        check()
    }

    fun schedule(elapsed: Long, remaining: Long?) {
        if (remaining == null || remaining <= 0L) {
            cancel()
            return
        }
        val at = elapsed + remaining
        if (due == at || failedAt == at) return
        cancel()
        if (at <= SystemClock.elapsedRealtime()) {
            check()
            return
        }
        // A single non-waking, explicit alarm for the upcoming user limit, never
        // a repeating timer. While the screen is off there is no active visit.
        if (canUseAlarm(context)) {
            try {
                val intent = Intent(context, GuardAlarmReceiver::class.java)
                    .setAction(GuardAlarmReceiver.ACTION)
                    .putExtra(GuardAlarmReceiver.EXTRA_DUE, at)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                val pending = PendingIntent.getBroadcast(context, 2010, intent,
                    PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                alarms.setExact(AlarmManager.ELAPSED_REALTIME, at, pending)
                delivery = pending
                due = at
                ServiceDiagnostics.alarmStatus("已安排系统闹钟复查")
                return
            } catch (_: RuntimeException) {
                // Access can change between the check and the binder call.
            }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                val callback = AlarmManager.OnAlarmListener { delivered(at) }
                alarms.setExact(AlarmManager.ELAPSED_REALTIME, at, "nuanke.limit", callback, null)
                due = at
                listener = callback
                ServiceDiagnostics.alarmStatus("已安排进程内定时复查")
                return
            } catch (_: RuntimeException) {
                // The foreground loop still works when the system rejects both.
            }
        }
        failedAt = at
        ServiceDiagnostics.alarmStatus("定时复查不可用，正在使用常规检查")
    }

    fun cancel() {
        failedAt = null
        due = null
        delivery?.let { alarm ->
            runCatching { alarms.cancel(alarm) }
            runCatching { alarm.cancel() }
        }
        delivery = null
        listener?.let { callback -> runCatching { alarms.cancel(callback) } }
        listener = null
    }

    companion object {
        fun canUseAlarm(context: Context) = Build.VERSION.SDK_INT < 31 || runCatching {
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        }.getOrDefault(false)
    }
}
