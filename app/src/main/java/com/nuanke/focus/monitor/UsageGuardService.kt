package com.nuanke.focus.monitor

import android.app.Service
import android.os.Build
import android.os.IBinder
import com.nuanke.focus.domain.ObservationTime
import com.nuanke.focus.domain.AppTransition
import com.nuanke.focus.domain.ForegroundEvents
import com.nuanke.focus.domain.ForegroundSample
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import com.nuanke.focus.NuankeApplication
import com.nuanke.focus.data.AppStore
import com.nuanke.focus.data.AppRule
import com.nuanke.focus.data.StoreSnapshot
import com.nuanke.focus.domain.BlockReason
import com.nuanke.focus.domain.ForegroundEntryTracker
import com.nuanke.focus.domain.RuleDecision
import com.nuanke.focus.domain.RuleEvaluator
import com.nuanke.focus.domain.TimeMath
import com.nuanke.focus.domain.UsageClock
import com.nuanke.focus.domain.DailyDurations
import com.nuanke.focus.diagnostics.ServiceDiagnostics
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class UsageGuardService : Service() {
    companion object {
        const val ACTION_STOP = "com.nuanke.focus.STOP_GUARD"
        const val ACTION_TEST = "com.nuanke.focus.TEST_GUARD"
        const val ACTION_CANCEL_TEST = "com.nuanke.focus.CANCEL_GUARD_TEST"
        private const val STALE_QUERY_MILLIS = 2_000L
    }

    private val store by lazy { (application as? NuankeApplication)?.store ?: AppStore(applicationContext) }
    private var connectionScope: CoroutineScope? = null
    private var overlay: BlockOverlay? = null
    private val notifications by lazy { GuardNotifications(this) }
    private val selfTest by lazy { GuardSelfTest(this, notifications) { stopGuard() } }
    private val timerBadge by lazy { GuardTimerBadge(this) }
    private val checks = Channel<Unit>(Channel.CONFLATED)
    private val deadline by lazy { GuardDeadline(this) { checks.trySend(Unit) } }
    private var notified = false
    private val entryTracker = ForegroundEntryTracker(emptySet())
    private val clock = UsageClock()
    private var snapshot: StoreSnapshot? = null
    private var activePackage: String? = null
    private var sessionElapsedMillis = 0L
    private var pendingUsageMillis = 0L
    private var usageEndMillis = 0L
    private var usageDate = ""
    private val dailyUsage = mutableMapOf<String, Long>()
    private val localCooldowns = mutableMapOf<String, Long>()
    private var retryOverlayAfter = 0L
    private var receiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) guarded("锁屏暂停") { resetObservation() }
        }
    }

    private val reader by lazy { UsageReader(this) }
    private val foreground = ForegroundEvents()
    private var selected = emptySet<String>()
    private var generation = 0L
    private var lastRead: ObservationTime? = null
    private var idleSince: Long? = null
    private var readInterrupted = false
    private var observationFloor = 0L
    private var stopReason: String? = null
    private var homeRequestedAt: Long? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !GuardAccess.requested(this)) return stopGuard()
        if (!GuardAccess.read(this).granted) return stopGuard("权限已关闭，请重新授权并启动守护")
        if (connectionScope != null) {
            when (intent?.action) {
                ACTION_TEST -> if (selected.isNotEmpty() && ServiceDiagnostics.activityVisible) {
                    // Never reuse the time from a visit just before opening Settings.
                    resetObservation()
                    // Keep the whole interval from this tap if the first background
                    // check is delayed. Only a later launch can start billing time.
                    val elapsed = SystemClock.elapsedRealtime()
                    lastRead = ObservationTime(observationFloor, elapsed, SystemClock.uptimeMillis())
                    idleSince = elapsed
                    selfTest.start()
                } else ServiceDiagnostics.testResult("请先启用至少一条应用限制，再试一次。")
                ACTION_CANCEL_TEST -> {
                    selfTest.finish("已取消自测。")
                    timerBadge.dismiss()
                    deadline.cancel()
                    checks.trySend(Unit)
                }
            }
            return START_STICKY
        }
        return try {
            notifications.start()
            connect()
            START_STICKY
        } catch (error: RuntimeException) {
            ServiceDiagnostics.error(this, "启动守护", error)
            stopGuard("无法启动守护，请查看本机诊断")
        }
    }

    private fun stopGuard(reason: String? = null): Int {
        GuardAccess.remember(this, false)
        stopReason = reason
        disconnect()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
    }

    private fun connect() {
        stopReason = null
        (application as? NuankeApplication)?.guardAlarm = deadline::delivered
        ServiceDiagnostics.connected(this)
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, filter)
            }
            receiverRegistered = true
        } catch (error: RuntimeException) {
            ServiceDiagnostics.error(this, "注册锁屏监听", error)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        connectionScope = scope
        scope.launch {
            while (isActive) {
                try {
                    store.snapshots.collect {
                        val previous = snapshot
                        if (previous != null && it.rules != previous.rules) {
                            localCooldowns.keys.removeAll { pkg ->
                                val old = previous.rules.firstOrNull { rule -> rule.packageName == pkg }
                                it.rules.none { rule -> rule.enabled && rule.hasSameLimits(old) }
                            }
                        }
                        if (previous?.rules != it.rules) {
                            val excluded = safetyPackages(this@UsageGuardService)
                            val next = it.rules.filter { rule -> rule.enabled && rule.packageName !in excluded }
                                .mapTo(mutableSetOf()) { rule -> rule.packageName }
                            if (next != selected) {
                                generation++
                                if (activePackage !in next) leaveForeground()
                                if (previous != null && (next.isEmpty() || selected.isEmpty())) resetObservation()
                                selected = next
                                if (next.isEmpty()) selfTest.finish("没有启用的规则，自测已结束。")
                            }
                        }
                        snapshot = it
                        refreshDate()
                        val stored = it.archive.days.firstOrNull { day -> day.date == usageDate }
                        stored?.appUsageMillis?.forEach { (pkg, millis) ->
                            dailyUsage[pkg] = maxOf(dailyUsage[pkg] ?: 0, millis)
                        }
                        ServiceDiagnostics.ready()
                        guarded("更新守护规则") { evaluateActivePackage() }
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    snapshot = null
                    selected = emptySet()
                    resetObservation()
                    ServiceDiagnostics.error(this@UsageGuardService, "加载守护规则", error)
                    delay(3_000)
                }
            }
        }
        scope.launch {
            clock.reset(SystemClock.elapsedRealtime())
            while (isActive) {
                var interval = 1_000L
                try {
                    if (!GuardAccess.requested(this@UsageGuardService)) {
                        stopGuard()
                        return@launch
                    }
                    if (!interactive()) {
                        if (activePackage != null || ServiceDiagnostics.health.value.observing) resetObservation()
                    } else if (!GuardAccess.read(this@UsageGuardService).granted) {
                        stopGuard("权限已关闭，请重新授权并启动守护")
                        return@launch
                    } else if (selected.isNotEmpty()) {
                        sample()
                    }
                    // Process exits and any late foreground data before expiring a search.
                    selfTest.checkTimeout()
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    interruptRead()
                    if (ServiceDiagnostics.health.value.issue == null) {
                        ServiceDiagnostics.error(this@UsageGuardService, "读取应用切换", error)
                    }
                    interval = 3_000L
                }
                // Deadline and regular checks share a single reader. Never run two
                // queries concurrently or act on an unverified timer callback.
                withTimeoutOrNull(interval) { checks.receive() }
            }
        }
    }

    private suspend fun sample(retry: Boolean = true) {
        val now = ObservationTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
        val previous = lastRead
        if (previous != null && !now.covers(previous)) {
            // An untrustworthy clock or sleep interval cannot be billed. Start a fresh
            // observation, allowing a recent resume to seed it without billing history.
            if (now.wall < previous.wall) observationFloor = 0L
            pauseObservation()
        }
        val epoch = generation
        val targets = selected
        // Always cover the interval since the last successful read, even after a
        // delayed main loop. The overlap lets a late launch join an active visit.
        val from = lastRead?.let { it.wall - 10_000L } ?: (now.wall - 60_000L)
        val events = withContext(Dispatchers.IO) { reader.read(maxOf(from, observationFloor), now.wall, targets) }
        if (epoch != generation) return
        if (!interactive()) { resetObservation(); return }
        val duration = (SystemClock.elapsedRealtime() - now.elapsed).coerceAtLeast(0)
        if (duration >= STALE_QUERY_MILLIS && retry) {
            // The process may have been suspended during the query. Re-read
            // the full interval through the present before acting on its result.
            ServiceDiagnostics.queryTime(duration)
            sample(retry = false)
            return
        }
        acceptEvents(events, now, duration)
    }

    internal fun acceptEvents(events: List<AppTransition>?, now: ObservationTime, readDuration: Long = 0L) {
        if (events == null || readDuration >= STALE_QUERY_MILLIS) {
            ServiceDiagnostics.queryTime(readDuration)
            interruptRead()
            ServiceDiagnostics.readUnavailable()
            return
        }
        readInterrupted = false
        val previous = lastRead
        val sample = foreground.consume(events, now.wall)
        val gap = previous?.let { now.elapsed - it.elapsed } ?: 0L
        val covered = previous != null && now.covers(previous)
        // A launch between two polls is timed from its own timestamp, never from an
        // earlier visit, time before service startup, or time on the Home screen.
        val entry = if (covered && sample.pkg != null && (sample.pkg != activePackage || sample.reentered)) {
            // Android can deliver the launch several polls late. The idle window
            // has not been charged to anyone. Only backfill within that window.
            val available = idleSince?.let { (now.elapsed - it).coerceIn(0, 10_000L) } ?: 0L
            foreground.startedAt?.let { (now.wall - it).coerceIn(0, maxOf(gap, available)) } ?: 0L
        } else 0L
        lastRead = now
        ServiceDiagnostics.sampled(now.wall, events.lastOrNull()?.time, gap, readDuration)
        applySample(sample.copy(verifiedGap = covered, entryMillis = entry, observedAt = now))
        idleSince = when {
            activePackage != null -> null
            ServiceDiagnostics.activityVisible -> now.elapsed
            else -> idleSince ?: now.elapsed
        }
    }

    private fun applySample(sample: ForegroundSample) {
        if (!interactive()) { resetObservation(); return }
        val pkg = sample.pkg.takeUnless { ServiceDiagnostics.activityVisible }
        val now = sample.observedAt ?: ObservationTime(
            System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
        // Attribute a delayed switch to its event time. Never bill both apps for the
        // same interval or open a reminder on the app that replaced the old one.
        if (activePackage != null && (pkg != activePackage || sample.reentered)) {
            val exitTime = foreground.firstExitAt ?: foreground.pausedAt
            val exit = if (sample.observedAt != null && exitTime != null) {
                (now.wall - exitTime).coerceIn(0, now.elapsed)
            } else 0L
            accrueUsage(now, exit, verifiedGap = sample.verifiedGap && exitTime != null)
            leaveForeground()
        }
        if (pkg == null) return
        if (pkg != activePackage) changePackage(pkg, now.elapsed - sample.entryMillis)
        val paused = foreground.pausedAt
        val pauseDelay = paused?.let { (now.wall - it).coerceIn(0, now.elapsed) } ?: 0L
        accrueUsage(now, pauseDelay, verifiedGap = sample.verifiedGap)
        if (pendingUsageMillis >= 5_000) flushPendingUsage()
        if (paused != null) return
        evaluateActivePackage()
        if (homeRequestedAt?.let { SystemClock.elapsedRealtime() - it >= 1_800L } == true) {
            overlay?.showHomeHint()
            homeRequestedAt = null
        }
    }

    private fun interruptRead() {
        // Keep an unblocked visit stationary until the reader can replay the
        // missing interval. Do not leave a stale window over an unknown app.
        if (ServiceDiagnostics.activityVisible) {
            resetObservation()
        } else {
            // Lose the window, not the visit. If the same app is confirmed on
            // recovery, reattach without another notification or block count.
            timerBadge.dismiss()
            overlay?.dismiss()
            if (selfTest.active && !selfTest.waitingForLimit) selfTest.onExit()
        }
        readInterrupted = true
        ServiceDiagnostics.idle()
    }

    private fun resetObservation() {
        observationFloor = System.currentTimeMillis()
        pauseObservation()
    }

    private fun pauseObservation() {
        generation++
        lastRead = null
        idleSince = null
        readInterrupted = false
        foreground.reset(observationFloor)
        ServiceDiagnostics.idle()
        leaveForeground()
    }

    private fun changePackage(foreground: String, startElapsed: Long) {
        val entry = entryTracker.observe(foreground) ?: return
        flushPendingUsage()
        activePackage = entry.packageName
        sessionElapsedMillis = 0
        retryOverlayAfter = 0
        homeRequestedAt = null
        clock.reset(startElapsed)
        overlay?.dismiss()
        notified = false
        ServiceDiagnostics.timing(0L)
    }

    private fun interactive(): Boolean =
        getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun refreshDate() {
        val date = LocalDate.now().toString()
        if (usageDate == date) return
        usageDate = date
        dailyUsage.clear()
        snapshot?.archive?.days?.firstOrNull { it.date == date }?.appUsageMillis?.let(dailyUsage::putAll)
    }

    private fun accrueUsage(now: ObservationTime, delayMillis: Long, verifiedGap: Boolean) {
        val delta = clock.tick(now.elapsed - delayMillis, interactive(), verifiedGap)
        refreshDate()
        val pkg = activePackage ?: return
        val rule = snapshot?.rules?.firstOrNull { it.packageName == pkg } ?: return
        if (!rule.enabled || entryTracker.isBlocked(pkg) || delta == 0L) return
        sessionElapsedMillis += delta
        if (!notified) ServiceDiagnostics.timing(sessionElapsedMillis)
        pendingUsageMillis += delta
        usageEndMillis = now.wall - delayMillis
        val todayPart = DailyDurations.split(usageEndMillis, delta)[usageDate] ?: 0
        dailyUsage[pkg] = (dailyUsage[pkg] ?: 0) + todayPart
    }

    private fun evaluateActivePackage() {
        val data = snapshot ?: return
        val pkg = activePackage ?: return
        if (!interactive() || ServiceDiagnostics.activityVisible || foreground.pausedAt != null || readInterrupted) return
        val rule = data.rules.firstOrNull { it.packageName == pkg }
        if (rule == null || !rule.enabled) {
            overlay?.dismiss()
            entryTracker.releaseBlock()
            sessionElapsedMillis = 0
            return
        }
        refreshDate()
        val now = System.currentTimeMillis()
        if ((localCooldowns[pkg] ?: Long.MAX_VALUE) <= now) localCooldowns.remove(pkg)
        val cooldown = maxOf(
            data.runtime.cooldowns.firstOrNull { it.packageName == pkg }?.untilEpochMillis ?: 0,
            localCooldowns[pkg] ?: 0,
        )
        val decision = RuleEvaluator.evaluate(
            rule, sessionElapsedMillis, dailyUsage[pkg] ?: 0, now,
            TimeMath.nextMidnightEpochMillis(now), cooldown,
            data.focus.blocks(pkg, now), data.focus.phaseEndsAtEpochMillis,
        )
        when (decision) {
            RuleDecision.Allow -> {
                if (entryTracker.isBlocked(pkg)) sessionElapsedMillis = 0
                overlay?.dismiss()
                entryTracker.releaseBlock()
                notified = false
                guarded("更新计时通知") { notifications.timing(sessionElapsedMillis) }
                if (selfTest.waitingForLimit && sessionElapsedMillis >= GuardSelfTest.TEST_LENGTH) {
                    timerBadge.dismiss()
                    flushPendingUsage()
                }
                selfTest.observe(sessionElapsedMillis)
                val remaining = listOfNotNull(
                    rule.sessionLimitMinutes.takeIf { it > 0 }?.let { it * 60_000L - sessionElapsedMillis },
                    rule.dailyLimitMinutes.takeIf { it > 0 }?.let { it * 60_000L - (dailyUsage[pkg] ?: 0L) },
                    if (selfTest.waitingForLimit) GuardSelfTest.TEST_LENGTH - sessionElapsedMillis else null,
                ).minOrNull()
                deadline.schedule(lastRead?.elapsed ?: SystemClock.elapsedRealtime(), remaining)
                if (selfTest.counting || (!selfTest.active && GuardAccess.showTimer(this))) {
                    timerBadge.render(sessionElapsedMillis, selfTest.counting, remaining)
                } else timerBadge.dismiss()
            }
            is RuleDecision.Block -> {
                deadline.cancel()
                timerBadge.dismiss()
                selfTest.finish("已触发正式限制，自测结束。")
                block(rule, decision)
            }
        }
    }

    private fun block(rule: AppRule, decision: RuleDecision.Block) {
        if (entryTracker.isBlocked(rule.packageName) && overlay?.isShowingFor(rule.packageName) == true) {
            overlay?.update(rule.reminder, decision)
            return
        }
        if (SystemClock.elapsedRealtime() < retryOverlayAfter || rule.packageName in safetyPackages(this)) return
        if (!notified) {
            notified = true
            guarded("发送限时通知") { notifications.remind(test = false) }
        }
        try {
            val currentOverlay = overlay ?: BlockOverlay(this).also { overlay = it }
            currentOverlay.show(rule.packageName, rule.appLabel, rule.reminder, decision,
                onStop = { stopGuard() },
                onConfirm = {
                    // Launch only from a visible user tap. A vendor can silently reject HOME.
                    // Keep the same reminder until a real exit instead of counting a new visit.
                    homeRequestedAt = SystemClock.elapsedRealtime()
                    guarded("返回桌面") {
                        startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                },
            )
            ServiceDiagnostics.reminderShown()
            if (entryTracker.markBlocked(rule.packageName)) {
                flushPendingUsage()
                sessionElapsedMillis = 0
                // Daily limits follow today's usage. Only a session can create a new cooldown.
                val until = decision.untilEpochMillis.takeIf { decision.reason == BlockReason.SESSION_LIMIT }
                if (until != null) localCooldowns[rule.packageName] = until
                val date = usageDate
                store.enqueue { store.recordBlock(rule, date, until) }
            }
        } catch (error: Exception) {
            // Do not count failed attachment or hammer WindowManager every tick.
            retryOverlayAfter = SystemClock.elapsedRealtime() + 5_000
            ServiceDiagnostics.error(this, "显示提醒", error)
        }
    }

    private fun flushPendingUsage() {
        val pkg = activePackage ?: return
        val elapsed = pendingUsageMillis
        if (elapsed <= 0) return
        pendingUsageMillis = 0
        val end = usageEndMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
        store.enqueue { store.addAppUsage(pkg, elapsed, end) }
    }

    private fun leaveForeground() {
        deadline.cancel()
        timerBadge.dismiss()
        if (activePackage != null) {
            selfTest.onExit(sessionElapsedMillis)
            guarded("更新计时通知") { notifications.standby() }
        }
        notified = false
        flushPendingUsage()
        activePackage = null
        homeRequestedAt = null
        sessionElapsedMillis = 0
        usageEndMillis = 0
        entryTracker.reset()
        clock.reset(SystemClock.elapsedRealtime())
        overlay?.dismiss()
    }

    private fun disconnect() {
        (application as? NuankeApplication)?.guardAlarm = null
        selfTest.finish("守护已停止，自测结束。")
        guarded("保存守护状态") { leaveForeground() }
        guarded("清除提醒") { notifications.clearAlert() }
        connectionScope?.cancel()
        connectionScope = null
        snapshot = null
        localCooldowns.clear()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
        ServiceDiagnostics.disconnected(this, stopReason)
    }

    private inline fun guarded(operation: String, block: () -> Unit) {
        try { block() } catch (error: Exception) {
            if (error is CancellationException) throw error
            ServiceDiagnostics.error(this, operation, error)
        }
    }

    override fun onDestroy() {
        if (connectionScope != null) disconnect()
        super.onDestroy()
    }
}
