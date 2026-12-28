package com.nuanke.focus.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import com.nuanke.focus.BuildConfig
import com.nuanke.focus.monitor.GuardAccess
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class GuardHealth(
    val connected: Boolean = false,
    val ready: Boolean = false,
    val issue: String? = null,
    val observing: Boolean = false,
    val lastReadMillis: Long = 0L,
    val lastEventMillis: Long = 0L,
    val longestGapMillis: Long = 0L,
    val lastVisitMillis: Long? = null,
    val lastReminder: String? = null,
    val testResult: String? = null,
    val testing: Boolean = false,
    val lastAlarm: String? = null,
    val lastDelivery: String? = null,
    val lastReadDuration: Long = 0L,
    val longestReadMillis: Long = 0L,
    val timerProblem: Boolean = false,
)

/** Local operational evidence only: no event packages, labels, content, or exception messages. */
object ServiceDiagnostics {
    private val mutableHealth = MutableStateFlow(GuardHealth())
    val health = mutableHealth.asStateFlow()
    private val visibleActivities = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    private var legacyVisible = false
    val activityVisible: Boolean get() = synchronized(visibleActivities) { legacyVisible || visibleActivities.isNotEmpty() }

    fun activityVisible(visible: Boolean) { synchronized(visibleActivities) { legacyVisible = visible } }
    fun activityVisible(owner: Any, visible: Boolean) {
        synchronized(visibleActivities) {
            if (visible) visibleActivities.add(owner) else visibleActivities.remove(owner)
        }
    }

    fun connected(context: Context) {
        mutableHealth.value = GuardHealth(connected = true)
        note(context, "守护已连接，正在加载规则")
    }

    fun ready() { mutableHealth.value = mutableHealth.value.copy(ready = true) }

    fun sampled(now: Long, lastEvent: Long?, gap: Long, readDuration: Long = 0L) {
        val health = mutableHealth.value
        mutableHealth.value = health.copy(
            observing = true,
            lastReadMillis = now,
            lastEventMillis = lastEvent ?: health.lastEventMillis,
            longestGapMillis = maxOf(health.longestGapMillis, gap),
            lastReadDuration = readDuration,
            longestReadMillis = maxOf(health.longestReadMillis, readDuration),
            issue = health.issue.takeUnless { it == "读取应用切换 暂时异常" || it == "系统暂未返回使用记录" },
        )
    }

    fun readUnavailable() {
        mutableHealth.value = health.value.copy(observing = false, issue = "系统暂未返回使用记录")
    }

    fun queryTime(duration: Long) {
        mutableHealth.value = health.value.copy(
            lastReadDuration = duration, longestReadMillis = maxOf(duration, health.value.longestReadMillis),
        )
    }

    fun timing(elapsed: Long) {
        mutableHealth.value = health.value.copy(lastVisitMillis = elapsed, lastReminder = null)
    }

    fun testResult(result: String, running: Boolean = false) {
        mutableHealth.value = health.value.copy(testResult = result, testing = running)
    }

    fun resetTestMetrics() {
        mutableHealth.value = health.value.copy(
            lastVisitMillis = null, lastReminder = null, longestGapMillis = 0L,
            lastAlarm = null, lastDelivery = null, lastReadDuration = 0L, longestReadMillis = 0L, timerProblem = false,
        )
    }

    fun alarmStatus(message: String) { mutableHealth.value = health.value.copy(lastAlarm = message) }
    fun alarmDelivered(message: String) { mutableHealth.value = health.value.copy(lastAlarm = null, lastDelivery = message) }
    fun timerProblem(failed: Boolean) { mutableHealth.value = health.value.copy(timerProblem = failed) }

    fun idle() { mutableHealth.value = mutableHealth.value.copy(observing = false) }

    fun reminderShown() {
        mutableHealth.value = health.value.copy(
            issue = health.value.issue.takeUnless { it == "显示提醒 暂时异常" },
            lastReminder = "已请求显示提醒",
        )
    }

    fun disconnected(context: Context, issue: String? = null) {
        mutableHealth.value = GuardHealth(issue = issue)
        note(context, "守护已断开")
    }

    fun error(context: Context, operation: String, error: Throwable) {
        mutableHealth.value = mutableHealth.value.copy(issue = "$operation 暂时异常",
            lastReminder = if (operation == "显示提醒") "到时，弹窗未能打开" else health.value.lastReminder)
        note(context, "$operation: ${sanitizedStack(error)}")
    }

    fun sanitizedStack(error: Throwable): String = buildString {
        var cause: Throwable? = error
        repeat(3) {
            cause?.let { failure ->
                appendLine().append(failure.javaClass.name)
                failure.stackTrace.take(8).forEach { frame -> appendLine().append("  ").append(frame) }
                cause = failure.cause.takeUnless { it === failure }
            }
        }
    }

    private fun note(context: Context, text: String) {
        runCatching {
            val prefs = context.getSharedPreferences("nuanke_service_diagnostics", Context.MODE_PRIVATE)
            val entry = "${java.time.Instant.now()} $text"
            val previous = prefs.getString("events", "").orEmpty()
            prefs.edit(commit = true) { putString("events", (entry + "\n\n" + previous).take(8_000)) }
        }
    }

    fun report(context: Context): String = buildString {
        appendLine("暖刻 ${BuildConfig.VERSION_NAME} 本机守护诊断")
        appendLine("Android API ${Build.VERSION.SDK_INT}")
        val access = GuardAccess.read(context)
        val state = health.value
        appendLine("使用情况 ${access.usage} · 悬浮窗 ${access.overlay} · 用户开启 ${GuardAccess.requested(context)}")
        appendLine("服务 ${state.connected} · 规则就绪 ${state.ready} · 读取中 ${state.observing}")
        appendLine("最近读取 ${state.lastReadMillis} · 最近切换事件 ${state.lastEventMillis}")
        appendLine("最长检查间隔 ${state.longestGapMillis} ms · 上次连续计时 ${state.lastVisitMillis ?: "未识别"} ms")
        state.lastReminder?.let { appendLine(it) }
        appendLine("最近查询耗时 ${state.lastReadDuration} ms · 最长查询耗时 ${state.longestReadMillis} ms")
        state.lastDelivery?.let { appendLine(it) }
        state.lastAlarm?.let { appendLine(it) }
        if (state.timerProblem) appendLine("悬浮计时未能显示")
        state.testResult?.let { appendLine(it) }
        state.issue?.let { appendLine(it) }
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                context.getSystemService(ActivityManager::class.java)
                    .getHistoricalProcessExitReasons(context.packageName, 0, 3)
                    .forEach { exit ->
                        appendLine("进程退出：${java.time.Instant.ofEpochMilli(exit.timestamp)}；原因码 ${exit.reason}；状态 ${exit.status}")
                    }
            }
        }
        appendLine(context.getSharedPreferences("nuanke_service_diagnostics", Context.MODE_PRIVATE).getString("events", "暂无事件"))
    }
}
