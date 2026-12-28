package com.nuanke.focus.monitor

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.nuanke.focus.MainActivity
import com.nuanke.focus.R
import com.nuanke.focus.domain.usageLabel

/** No package names, app labels or user-entered text in the notification shade. */
internal class GuardNotifications(private val service: UsageGuardService) {
    private val manager = service.getSystemService(NotificationManager::class.java)
    private val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    private val open = PendingIntent.getActivity(service, STATUS_ID, Intent(service, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
    private val stop = PendingIntent.getService(service, 2002, Intent(service, UsageGuardService::class.java)
        .setAction(UsageGuardService.ACTION_STOP), flags)
    private var lastText = IDLE

    fun start() {
        manager.createNotificationChannel(
            NotificationChannel(STATUS_CHANNEL, service.getString(R.string.guard_channel), NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL, "应用限时提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
            }
        )
        service.startForeground(STATUS_ID, status(IDLE))
    }

    private fun status(text: String) = NotificationCompat.Builder(service, STATUS_CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("${service.getString(R.string.app_name)} · 应用守护")
        .setContentText(text)
        .setContentIntent(open)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .addAction(0, "停止守护", stop)
        .build()

    // Render only measured time. An independent chronometer would keep ticking if
    // the vendor paused the guard. Bound updates to once per five seconds of use.
    fun timing(millis: Long) {
        val measured = millis / 5_000 * 5_000
        update(if (measured == 0L) "已识别受限应用，开始计时" else "本次已计时 ${usageLabel(measured)}")
    }

    fun standby() = update(IDLE)

    private fun update(text: String) {
        if (lastText == text) return
        lastText = text
        if (canPost(service)) manager.notify(STATUS_ID, status(text))
    }

    fun remind(test: Boolean): Boolean {
        if (!test) update("已到提醒时间，休息一下吧")
        if (!alertsEnabled(service)) return false
        val alert = NotificationCompat.Builder(service, ALERT_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (test) "暖刻 · 10 秒自测" else "暖刻 · 该休息了")
            .setContentText(if (test) "已识别受限应用并计时 10 秒。" else "已到提醒时间，先回到桌面吧。")
            .setContentIntent(open)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(60_000)
            .setAutoCancel(true)
            .build()
        manager.notify(ALERT_ID, alert)
        return true
    }

    fun clearAlert() = manager.cancel(ALERT_ID)

    companion object {
        private const val IDLE = "正在等待受限应用，点此打开暖刻"
        private const val STATUS_CHANNEL = "nuanke_guard"
        private const val ALERT_CHANNEL = "nuanke_guard_limit"
        private const val STATUS_ID = 2001
        const val ALERT_ID = 2003

        private fun canPost(context: Context): Boolean =
            (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
                context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

        fun alertsEnabled(context: Context): Boolean = canPost(context) &&
            context.getSystemService(NotificationManager::class.java).getNotificationChannel(ALERT_CHANNEL)
                ?.importance != NotificationManager.IMPORTANCE_NONE
    }
}
