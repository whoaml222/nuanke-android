package com.nuanke.focus

import android.app.KeyguardManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.AppOpsManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import com.nuanke.focus.monitor.GuardAccess
import com.nuanke.focus.monitor.GuardAlarmReceiver
import com.nuanke.focus.monitor.GuardTimerBadge
import com.nuanke.focus.monitor.GuardNotifications
import com.nuanke.focus.monitor.GuardSelfTest
import com.nuanke.focus.monitor.BlockOverlay
import com.nuanke.focus.monitor.UsageReader
import com.nuanke.focus.domain.ForegroundEvents
import com.nuanke.focus.domain.ForegroundSample
import com.nuanke.focus.domain.AppTransition
import com.nuanke.focus.domain.ObservationTime
import org.robolectric.shadows.ShadowSettings
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.nuanke.focus.data.AppStore
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import com.nuanke.focus.data.AppRule
import com.nuanke.focus.data.FocusPhase
import com.nuanke.focus.data.FocusState
import com.nuanke.focus.diagnostics.ServiceDiagnostics
import com.nuanke.focus.focus.FocusTimerService
import com.nuanke.focus.focus.FocusPeriod
import com.nuanke.focus.focus.FocusCycle
import com.nuanke.focus.monitor.UsageGuardService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

// Android's process-wide DataStore delegate outlives Robolectric's per-test application.
// Use one real file and one IO lifetime per simulated process, shared by its services.
class ServiceTestApplication : NuankeApplication() {
    private val file by lazy { java.io.File(filesDir, "guard-${java.util.UUID.randomUUID()}.preferences_pb") }
    private val lifetime = SupervisorJob()
    override val store by lazy { openStore(lifetime) }

    fun openStore(job: kotlinx.coroutines.Job): AppStore {
        val scope = CoroutineScope(job + Dispatchers.IO.limitedParallelism(1))
        val data = PreferenceDataStoreFactory.create(scope = scope) { file }
        return AppStore(this, data, scope)
    }

    suspend fun closeStore() = lifetime.cancelAndJoin()
}

/** Framework-backed lifecycle/storage/overlay checks, not a substitute for a vivo device test. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34, 36], application = ServiceTestApplication::class)
class ServiceRuntimeTest {
    private val dispatcher = StandardTestDispatcher()
    private val app get() = RuntimeEnvironment.getApplication() as ServiceTestApplication
    private val store get() = app.store

    @Before fun before() {
        Dispatchers.setMain(dispatcher)
        ServiceDiagnostics.activityVisible(false)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        // Finish the initial disk read before racing the first write against startup.
        // This is a fresh test process, so even the first snapshot must be empty.
        assertTrue(io { store.snapshots.first() }.rules.isEmpty())
    }

    @After fun after() {
        ShadowSettings.setCanDrawOverlays(false)
        runBlocking { app.closeStore() }
        Dispatchers.resetMain()
        ServiceDiagnostics.activityVisible(false)
    }

    private fun awaitMain(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            dispatcher.scheduler.advanceTimeBy(10)
            dispatcher.scheduler.runCurrent()
            Thread.sleep(10)
        }
        dispatcher.scheduler.runCurrent()
        assertTrue("Asynchronous state did not settle\n${ServiceDiagnostics.report(app)}", condition())
    }

    private fun <T> io(block: suspend () -> T): T {
        val task = CoroutineScope(Dispatchers.IO).async { withTimeout(10000) { block() } }
        awaitMain { task.isCompleted }
        return runBlocking { task.await() }
    }

    // DataStore commits before the service collects the new snapshot. A ready signal can
    // refer to the previous replay, especially on fast CI runners.
    private fun awaitRule(service: UsageGuardService, rule: AppRule) {
        assertSame(app, service.application)
        assertEquals(listOf(rule), io { store.rules.first { it.isNotEmpty() } })
        awaitMain {
            ServiceDiagnostics.health.value.ready &&
                ReflectionHelpers.getField<com.nuanke.focus.data.StoreSnapshot?>(service, "snapshot")
                    ?.rules?.contains(rule) == true
        }
    }

    private fun grantUsage(granted: Boolean) {
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS, app.applicationInfo.uid, app.packageName,
            if (granted) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED
        )
    }

    private fun allowNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        assertTrue(GuardNotifications.alertsEnabled(app))
    }

    private fun beginSelfTest(service: UsageGuardService) {
        ServiceDiagnostics.activityVisible(true)
        try {
            service.onStartCommand(Intent().setAction(UsageGuardService.ACTION_TEST), 0, 2)
            assertTrue(ServiceDiagnostics.health.value.testing)
        } finally { ServiceDiagnostics.activityVisible(false) }
    }

    private fun start(service: UsageGuardService) {
        grantUsage(true)
        ShadowSettings.setCanDrawOverlays(true)
        GuardAccess.remember(app, true)
        assertEquals(Service.START_STICKY, service.onStartCommand(Intent(), 0, 1))
    }

    private var eventTime = System.currentTimeMillis() - 2_000

    @Suppress("DEPRECATION")
    private fun resume(pkg: String) {
        shadowOf(app.getSystemService(UsageStatsManager::class.java)).addEvent(
            pkg, ++eventTime, UsageEvents.Event.MOVE_TO_FOREGROUND
        )
    }

    private fun event(service: UsageGuardService, pkg: String) {
        resume(pkg)
        val now = System.currentTimeMillis()
        val selected = ReflectionHelpers.getField<Set<String>>(service, "selected")
        val batch = requireNotNull(UsageReader(app).read(eventTime, now, selected))
        val tracker = ReflectionHelpers.getField<ForegroundEvents>(service, "foreground")
        ReflectionHelpers.callInstanceMethod<Unit>(service, "applySample",
            ReflectionHelpers.ClassParameter.from(ForegroundSample::class.java, tracker.consume(batch, now)))
    }

    @Test fun `both special permissions and user activation are required`() {
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            grantUsage(false)
            ShadowSettings.setCanDrawOverlays(true)
            assertFalse(GuardAccess.read(app).granted)
            GuardAccess.remember(app, true)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 1))
            assertFalse(GuardAccess.requested(app))
            grantUsage(true)
            ShadowSettings.setCanDrawOverlays(false)
            GuardAccess.remember(app, true)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 2))
            ShadowSettings.setCanDrawOverlays(true)
            assertTrue(GuardAccess.read(app).granted)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 3))
            assertFalse(ServiceDiagnostics.health.value.connected)
        } finally { controller.destroy() }
    }

    @Test fun `guard startup is idempotent and notification stop persists through restart`() {
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitMain { ServiceDiagnostics.health.value.ready }
            val scope = ReflectionHelpers.getField<Any>(service, "connectionScope")
            assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 2))
            assertSame(scope, ReflectionHelpers.getField<Any>(service, "connectionScope"))
            assertFalse(ServiceDiagnostics.health.value.observing)
            val notice = shadowOf(service).lastForegroundNotification
            assertEquals(android.app.Notification.VISIBILITY_PRIVATE, notice.visibility)
            assertEquals("停止守护", notice.actions.single().title.toString())
            service.onStartCommand(Intent().setAction(UsageGuardService.ACTION_STOP), 0, 3)
            assertFalse(ServiceDiagnostics.health.value.connected)
            assertFalse(GuardAccess.requested(app))
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 4))
        } finally { controller.destroy() }
    }

    @Test fun `actual polling reads usage events and revocation stops a visible focus block`() {
        val rule = AppRule("limited.video", "测试")
        io {
            store.upsertRule(rule)
            store.setFocusState(FocusState(running = true, phase = FocusPhase.FOCUS,
                blockedPackages = setOf(rule.packageName), phaseEndsAtEpochMillis = System.currentTimeMillis() + 60_000))
        }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            resume("unrelated.private")
            resume(rule.packageName)
            dispatcher.scheduler.advanceTimeBy(1_001)
            awaitMain { ReflectionHelpers.getField<Any?>(service, "overlay") != null }
            val overlay = ReflectionHelpers.getField<Any>(service, "overlay")
            val view = ReflectionHelpers.getField<android.view.View>(overlay, "view")
            assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                (view.layoutParams as WindowManager.LayoutParams).type)
            assertFalse(ServiceDiagnostics.report(app).contains(rule.packageName))
            assertFalse(ServiceDiagnostics.report(app).contains("unrelated.private"))
            grantUsage(false)
            dispatcher.scheduler.advanceTimeBy(1_001)
            awaitMain { !ServiceDiagnostics.health.value.connected }
            assertNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            assertFalse(GuardAccess.requested(app))
        } finally { controller.destroy() }
    }

    @Test fun `a late launch and a temporarily unavailable event stream do not drop a continuous minute`() {
        val rule = AppRule("video.late", "测试视频", sessionLimitMinutes = 1)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            val start = ObservationTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            fun at(offset: Long) = ObservationTime(start.wall + offset, start.elapsed + offset, start.uptime + offset)
            service.acceptEvents(emptyList(), start)
            service.acceptEvents(emptyList(), at(5_000))
            service.acceptEvents(listOf(AppTransition(start.wall + 1_000, rule.packageName, true)), at(6_000))
            assertEquals(5_000L, ServiceDiagnostics.health.value.lastVisitMillis)
            service.acceptEvents(emptyList(), at(58_000))
            service.acceptEvents(null, at(61_000))
            assertFalse(ServiceDiagnostics.health.value.observing)
            assertNull(ReflectionHelpers.getField<Any?>(service, "overlay"))
            service.acceptEvents(emptyList(), at(62_000))
            assertEquals(61_000L, ServiceDiagnostics.health.value.lastVisitMillis)
            assertTrue(ServiceDiagnostics.health.value.observing)
            assertNull(ServiceDiagnostics.health.value.issue)
            assertNotNull(ReflectionHelpers.getField<Any?>(service, "overlay"))
            assertEquals(1, io { store.snapshots.first { it.runtime.cooldowns.isNotEmpty() } }.archive.days.sumOf { it.blockedAttempts })
        } finally { controller.destroy() }
    }

    @Test fun `a failed query while blocked hides the window without recounting the same visit`() {
        val rule = AppRule("video.temporary", "测试应用", sessionLimitMinutes = 1)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            allowNotifications()
            start(service)
            awaitRule(service, rule)
            val start = ObservationTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            fun at(offset: Long) = ObservationTime(start.wall + offset, start.elapsed + offset, start.uptime + offset)
            service.acceptEvents(listOf(AppTransition(start.wall, rule.packageName, true)), start)
            service.acceptEvents(emptyList(), at(60_000))
            val overlay = ReflectionHelpers.getField<BlockOverlay>(service, "overlay")
            assertTrue(overlay.isShowingFor(rule.packageName))
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.cancel(GuardNotifications.ALERT_ID)
            service.acceptEvents(null, at(61_000))
            assertFalse(overlay.isShowingFor(rule.packageName))
            service.acceptEvents(emptyList(), at(62_000))
            assertTrue(overlay.isShowingFor(rule.packageName))
            assertNull(shadowOf(manager).getNotification(GuardNotifications.ALERT_ID))
            service.acceptEvents(null, at(63_000))
            service.acceptEvents(listOf(AppTransition(start.wall + 63_500, null, true)), at(64_000))
            assertFalse(overlay.isShowingFor(rule.packageName))
            val saved = io { store.snapshots.first { it.runtime.cooldowns.isNotEmpty() } }
            assertEquals(1, saved.archive.days.sumOf { it.blockedAttempts })
        } finally { controller.destroy() }
    }

    @Test fun `deadline uses the first actual limit and the callback rechecks who is in front`() {
        val rule = AppRule("video.deadline", "测试视频", sessionLimitMinutes = 3, dailyLimitMinutes = 1)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        try {
            start(service)
            awaitRule(service, rule)
            event(service, rule.packageName)
            val alarm = alarms.scheduledAlarms.singleOrNull { it.tag == "nuanke.limit" }
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                assertNotNull(alarm)
                assertEquals(SystemClock.elapsedRealtime() + 60_000L, alarm!!.triggerAtMs)
                assertEquals(AlarmManager.ELAPSED_REALTIME, alarm.type)
                resume("home.unrestricted")
                requireNotNull(alarm.onAlarmListener).onAlarm()
                dispatcher.scheduler.runCurrent()
                awaitMain { ReflectionHelpers.getField<Any?>(service, "activePackage") == null }
                assertNull(ReflectionHelpers.getField<Any?>(service, "overlay"))
            } else assertNull(alarm)
        } finally { controller.destroy() }
    }

    @Test fun `a single video launch reaches the limit during empty delayed polls and alerts just once`() {
        val rule = AppRule("video.uninterrupted", "测试视频", sessionLimitMinutes = 1, cooldownMinutes = 1)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            var wall = System.currentTimeMillis()
            fun tick(seconds: Long, vararg events: AppTransition) {
                ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
                wall += seconds * 1_000
                service.acceptEvents(events.toList(), ObservationTime(wall, SystemClock.elapsedRealtime(), SystemClock.uptimeMillis()))
            }
            tick(0, AppTransition(wall, rule.packageName, true))
            tick(4)
            tick(8)
            tick(12)
            tick(35)
            assertEquals(59_000L, ReflectionHelpers.getField<Long>(service, "sessionElapsedMillis"))
            assertNull(ReflectionHelpers.getField<Any?>(service, "overlay"))
            tick(1)
            val overlay = ReflectionHelpers.getField<Any>(service, "overlay")
            val view = ReflectionHelpers.getField<android.view.View>(overlay, "view")
            repeat(8) { tick(1) }
            assertSame(view, ReflectionHelpers.getField<android.view.View>(overlay, "view"))
            val saved = io { store.snapshots.first { it.runtime.cooldowns.isNotEmpty() } }
            assertEquals(60_000L, saved.archive.days.sumOf { it.appUsageMillis[rule.packageName] ?: 0 })
            assertEquals(1, saved.archive.days.sumOf { it.blockedAttempts })
            assertEquals(35_000L, ServiceDiagnostics.health.value.longestGapMillis)
        } finally { controller.destroy() }
    }

    @Test fun `a delayed switch splits time between selected apps without charging both`() {
        val first = AppRule("one.test", "第一个")
        val second = AppRule("two.test", "第二个")
        io {
            store.upsertRule(first)
            store.upsertRule(second)
        }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitMain { ReflectionHelpers.getField<Set<String>>(service, "selected").size == 2 }
            val start = ObservationTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            fun at(offset: Long) = ObservationTime(start.wall + offset, start.elapsed + offset, start.uptime + offset)
            service.acceptEvents(listOf(AppTransition(start.wall, first.packageName, true)), start)
            service.acceptEvents(listOf(AppTransition(start.wall + 8_500, first.packageName, false),
                AppTransition(start.wall + 9_000, second.packageName, true)), at(11_000))
            service.acceptEvents(listOf(AppTransition(start.wall + 11_300, null, true)), at(12_000))
            val days = io { store.statsArchive.first { it.days.any { d -> d.appUsageMillis.containsKey(second.packageName) } } }.days
            assertEquals(8_500L, days.sumOf { it.appUsageMillis[first.packageName] ?: 0L })
            assertEquals(2_300L, days.sumOf { it.appUsageMillis[second.packageName] ?: 0L })
        } finally { controller.destroy() }
    }

    @Test fun `lock or a home visit in a delayed poll excludes time spent away from the video`() {
        val rule = AppRule("video.switch", "测试视频", sessionLimitMinutes = 1)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            val wall = System.currentTimeMillis()
            val start = ObservationTime(wall, SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            service.acceptEvents(listOf(AppTransition(wall, rule.packageName, true)), start)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(90))
            service.acceptEvents(listOf(AppTransition(wall + 3_000, null, true),
                AppTransition(wall + 86_000, rule.packageName, true)),
                ObservationTime(wall + 90_000, start.elapsed + 90_000, start.uptime + 90_000))
            assertEquals(4_000L, ReflectionHelpers.getField<Long>(service, "sessionElapsedMillis"))
            assertNull(ReflectionHelpers.getField<Any?>(service, "overlay"))
            shadowOf(app.getSystemService(UsageStatsManager::class.java)).addEvent(
                "android", wall + 91_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE)
            val events = requireNotNull(UsageReader(app).read(wall + 90_000, wall + 95_000, setOf(rule.packageName)))
            assertEquals(listOf(AppTransition(wall + 91_000, null, true)), events)
            service.acceptEvents(events, ObservationTime(wall + 95_000, start.elapsed + 95_000, start.uptime + 95_000))
            assertNull(ReflectionHelpers.getField<Any?>(service, "activePackage"))
            val archive = io { store.statsArchive.first { it.days.sumOf { day -> day.appUsageMillis[rule.packageName] ?: 0 } >= 8_000 } }
            assertEquals(8_000L, archive.days.sumOf { it.appUsageMillis[rule.packageName] ?: 0 })
        } finally { controller.destroy() }
    }

    @Test fun `ten second check observes real usage without triggering a cooldown and the real limit still applies`() {
        val rule = AppRule("video.user", "私密应用名", sessionLimitMinutes = 1, reminder = "私密提醒")
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            allowNotifications()
            start(service)
            awaitRule(service, rule)
            beginSelfTest(service)
            val wall = System.currentTimeMillis()
            val began = SystemClock.elapsedRealtime()
            var elapsed = 0L
            fun tick(seconds: Long) {
                elapsed += seconds * 1_000
                // Button.performClick can itself advance Robolectric's clock. Land on
                // the exact visit timestamp, including any time spent in that click.
                ShadowSystemClock.advanceBy(Duration.ofMillis(began + elapsed - SystemClock.elapsedRealtime()))
                val events = if (elapsed == 0L) listOf(AppTransition(wall, rule.packageName, true)) else emptyList()
                service.acceptEvents(events, ObservationTime(wall + elapsed, SystemClock.elapsedRealtime(), SystemClock.uptimeMillis()))
            }
            val test = ReflectionHelpers.callInstanceMethod<GuardSelfTest>(service, "getSelfTest")
            val notices = shadowOf(app.getSystemService(NotificationManager::class.java))
            tick(0)
            tick(5)
            assertTrue(notices.getNotification(2001).extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.contains("5 秒") == true)
            tick(4)
            assertNull(ReflectionHelpers.getField<BlockOverlay?>(test, "window"))
            tick(1)
            val overlay = ReflectionHelpers.getField<BlockOverlay>(test, "window")
            val scroll = ReflectionHelpers.getField<android.widget.ScrollView>(overlay, "view")
            val card = (scroll.getChildAt(0) as android.view.ViewGroup).getChildAt(0) as android.view.ViewGroup
            val notice = notices.getNotification(GuardNotifications.ALERT_ID)
            assertEquals(android.app.Notification.VISIBILITY_PRIVATE, notice.visibility)
            assertTrue(notice.extras.getString(android.app.Notification.EXTRA_TITLE)!!.contains("自测"))
            assertTrue(card.getChildAt(4).performClick())
            assertNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            assertFalse(ServiceDiagnostics.health.value.testing)
            assertTrue(ServiceDiagnostics.health.value.testResult!!.contains("自测通过"))
            val saved = io { store.snapshots.first { it.archive.days.sumOf { d -> d.appUsageMillis[rule.packageName] ?: 0L } == 10_000L } }
            assertEquals(0, saved.archive.days.sumOf { it.blockedAttempts })
            assertTrue(saved.runtime.cooldowns.isEmpty())
            assertEquals(listOf(rule), saved.rules)
            tick(50)
            val realAlert = notices.getNotification(GuardNotifications.ALERT_ID)
            assertFalse(realAlert.extras.getString(android.app.Notification.EXTRA_TITLE)!!.contains("自测"))
            val exposed = realAlert.extras.toString() + ServiceDiagnostics.report(app)
            assertFalse(exposed.contains(rule.packageName))
            assertFalse(exposed.contains(rule.appLabel))
            assertFalse(exposed.contains(rule.reminder))
            assertEquals(60_000L, ServiceDiagnostics.health.value.lastVisitMillis)
            assertEquals(1, io { store.snapshots.first { it.runtime.cooldowns.isNotEmpty() } }.archive.days.sumOf { it.blockedAttempts })
        } finally { controller.destroy() }
    }

    @Test fun `system deadline reaches the active guard and stop cancels all future checks`() {
        val rule = AppRule("video.system", "测试应用", sessionLimitMinutes = 1)
        io { store.upsertRule(rule) }
        if (android.os.Build.VERSION.SDK_INT >= 31) org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        try {
            start(service)
            awaitRule(service, rule)
            beginSelfTest(service)
            val now = ObservationTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            service.acceptEvents(listOf(AppTransition(now.wall, rule.packageName, true)), now)
            val alarm = alarms.scheduledAlarms.single { it.operation != null }
            val intent = shadowOf(requireNotNull(alarm.operation)).savedIntent
            assertEquals(GuardAlarmReceiver::class.java.name, intent.component?.className)
            assertEquals(GuardAlarmReceiver.ACTION, intent.action)
            assertEquals(setOf(GuardAlarmReceiver.EXTRA_DUE), intent.extras!!.keySet())
            assertEquals(now.elapsed + 10_000, alarm.triggerAtMs)
            assertEquals(AlarmManager.ELAPSED_REALTIME, alarm.getType())
            val badge = ReflectionHelpers.callInstanceMethod<GuardTimerBadge>(service, "getTimerBadge")
            val label = ReflectionHelpers.getField<android.widget.TextView>(badge, "view")
            assertTrue(label.text.contains("10 秒"))
            val params = label.layoutParams as WindowManager.LayoutParams
            assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
            assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
            val receiver = GuardAlarmReceiver()
            receiver.onReceive(app, Intent(intent).putExtra(GuardAlarmReceiver.EXTRA_DUE, 123L))
            assertTrue(ServiceDiagnostics.health.value.lastAlarm!!.contains("安排"))
            ShadowSystemClock.advanceBy(Duration.ofMillis(alarm.triggerAtMs - SystemClock.elapsedRealtime()))
            receiver.onReceive(app, intent)
            assertTrue(ServiceDiagnostics.health.value.lastDelivery!!.contains("已触发"))
            service.acceptEvents(emptyList(), ObservationTime(now.wall + 10_000, now.elapsed + 10_000, now.uptime + 10_000))
            val test = ReflectionHelpers.callInstanceMethod<GuardSelfTest>(service, "getSelfTest")
            assertNotNull(ReflectionHelpers.getField<Any?>(test, "window"))
            assertEquals(now.elapsed + 60_000, alarms.scheduledAlarms.single { it.operation != null }.triggerAtMs)
            service.onStartCommand(Intent().setAction(UsageGuardService.ACTION_STOP), 0, 4)
            assertNull(ReflectionHelpers.getField<Any?>(badge, "view"))
            assertTrue(alarms.scheduledAlarms.none { it.operation != null })
            receiver.onReceive(app, intent)
            assertNull(app.guardAlarm)
            assertFalse(ServiceDiagnostics.health.value.connected)
        } finally {
            controller.destroy()
            if (android.os.Build.VERSION.SDK_INT >= 31) org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        }
    }

    @Test fun `one minute rule fires just once after a 113 second gap and removes the timer`() {
        val rule = AppRule("video.long", "测试应用", sessionLimitMinutes = 1, cooldownMinutes = 1)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            allowNotifications()
            start(service)
            awaitRule(service, rule)
            val start = ObservationTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            fun at(ms: Long) = ObservationTime(start.wall + ms, start.elapsed + ms, start.uptime + ms)
            service.acceptEvents(listOf(AppTransition(start.wall, rule.packageName, true)), start)
            val badge = ReflectionHelpers.callInstanceMethod<GuardTimerBadge>(service, "getTimerBadge")
            assertNull(ReflectionHelpers.getField<Any?>(badge, "view"))
            GuardAccess.setShowTimer(app, true)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
            service.acceptEvents(emptyList(), at(4_000))
            assertTrue(ReflectionHelpers.getField<android.widget.TextView>(badge, "view").text.contains("56 秒"))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(113))
            service.acceptEvents(emptyList(), at(117_000))
            assertNull(ReflectionHelpers.getField<Any?>(badge, "view"))
            val overlay = ReflectionHelpers.getField<BlockOverlay>(service, "overlay")
            val view = ReflectionHelpers.getField<android.view.View>(overlay, "view")
            assertNotNull(view)
            assertNotNull(shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(GuardNotifications.ALERT_ID))
            repeat(5) { service.acceptEvents(emptyList(), at(117_000)) }
            assertSame(view, ReflectionHelpers.getField<android.view.View>(overlay, "view"))
            val saved = io { store.snapshots.first { it.runtime.cooldowns.isNotEmpty() } }
            assertEquals(117_000L, saved.archive.days.sumOf { it.appUsageMillis[rule.packageName] ?: 0 })
            assertEquals(1, saved.archive.days.sumOf { it.blockedAttempts })
        } finally {
            GuardAccess.setShowTimer(app, false)
            controller.destroy()
        }
    }

    @Test fun `delayed test after exit explains a missed alert and never covers the next app`() {
        val rule = AppRule("video.exit", "测试应用", sessionLimitMinutes = 5)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            allowNotifications()
            start(service)
            awaitRule(service, rule)
            beginSelfTest(service)
            val start = ObservationTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            fun at(ms: Long) = ObservationTime(start.wall + ms, start.elapsed + ms, start.uptime + ms)
            service.acceptEvents(listOf(AppTransition(start.wall, rule.packageName, true)), start)
            service.acceptEvents(emptyList(), at(4_000))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(117))
            ServiceDiagnostics.activityVisible(true)
            service.acceptEvents(listOf(AppTransition(start.wall + 116_000, null, true)), at(117_000))
            val health = ServiceDiagnostics.health.value
            assertEquals(116_000L, health.lastVisitMillis)
            assertFalse(health.testing)
            assertTrue(health.testResult!!.contains("错过"))
            assertNull(ReflectionHelpers.getField<Any?>(service, "overlay"))
            assertNull(shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(GuardNotifications.ALERT_ID))
            val test = ReflectionHelpers.callInstanceMethod<GuardSelfTest>(service, "getSelfTest")
            assertNull(ReflectionHelpers.getField<Any?>(test, "window"))
            beginSelfTest(service)
            assertNull(ServiceDiagnostics.health.value.lastVisitMillis)
            assertEquals(0L, ServiceDiagnostics.health.value.longestGapMillis)
        } finally { controller.destroy() }
    }

    @Test fun `a stale query cannot show a test over the new app while awaiting a fresh read`() {
        val rule = AppRule("video.stale", "测试应用", sessionLimitMinutes = 5)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            beginSelfTest(service)
            val start = ObservationTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            fun at(ms: Long) = ObservationTime(start.wall + ms, start.elapsed + ms, start.uptime + ms)
            service.acceptEvents(listOf(AppTransition(start.wall, rule.packageName, true)), start)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(117))
            service.acceptEvents(emptyList(), at(10_000), readDuration = 107_000)
            val test = ReflectionHelpers.callInstanceMethod<GuardSelfTest>(service, "getSelfTest")
            assertNull(ReflectionHelpers.getField<Any?>(test, "window"))
            assertFalse(ServiceDiagnostics.health.value.observing)
            service.acceptEvents(listOf(AppTransition(start.wall + 11_000, null, true)), at(117_000))
            assertNull(ReflectionHelpers.getField<Any?>(test, "window"))
            val health = ServiceDiagnostics.health.value
            assertTrue(health.testResult!!.contains("错过"))
            assertEquals(107_000L, health.longestReadMillis)
            assertEquals(11_000L, health.lastVisitMillis)
        } finally { controller.destroy() }
    }

    @Test fun `a delayed first poll only counts time since an actual launch after the tap`() {
        val rule = AppRule("video.first", "测试应用", sessionLimitMinutes = 5)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            beginSelfTest(service)
            val start = ReflectionHelpers.getField<ObservationTime>(service, "lastRead")
            ShadowSystemClock.advanceBy(Duration.ofSeconds(113))
            val now = ObservationTime(start.wall + 113_000, start.elapsed + 113_000, start.uptime + 113_000)
            service.acceptEvents(listOf(
                AppTransition(start.wall - 500, rule.packageName, true),
                AppTransition(start.wall + 3_000, rule.packageName, true),
            ), now)
            val test = ReflectionHelpers.callInstanceMethod<GuardSelfTest>(service, "getSelfTest")
            test.checkTimeout()
            assertEquals(110_000L, ServiceDiagnostics.health.value.lastVisitMillis)
            assertEquals(113_000L, ServiceDiagnostics.health.value.longestGapMillis)
            assertNotNull(ReflectionHelpers.getField<Any?>(test, "window"))
        } finally { controller.destroy() }
    }

    @Test fun `a 113 second pause after four seconds cannot expire the active ten second test`() {
        val rule = AppRule("video.slow", "测试应用", sessionLimitMinutes = 5)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            allowNotifications()
            start(service)
            awaitRule(service, rule)
            beginSelfTest(service)
            val test = ReflectionHelpers.callInstanceMethod<GuardSelfTest>(service, "getSelfTest")
            val start = ObservationTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            fun at(ms: Long) = ObservationTime(start.wall + ms, start.elapsed + ms, start.uptime + ms)
            service.acceptEvents(listOf(AppTransition(start.wall, rule.packageName, true)), start)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
            service.acceptEvents(emptyList(), at(4_000))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(113))
            test.checkTimeout()
            service.acceptEvents(emptyList(), at(117_000))
            assertEquals(117_000L, ServiceDiagnostics.health.value.lastVisitMillis)
            assertEquals(113_000L, ServiceDiagnostics.health.value.longestGapMillis)
            assertNotNull(ReflectionHelpers.getField<Any?>(test, "window"))
            assertTrue(ServiceDiagnostics.health.value.testResult!!.contains("延迟"))
            assertNotNull(shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(GuardNotifications.ALERT_ID))
            assertTrue(io { store.runtimeState.first() }.cooldowns.isEmpty())
        } finally { controller.destroy() }
    }

    @Test fun `self test expires when no matching app appears and cancellation disarms it`() {
        val rule = AppRule("video.abandoned", "测试")
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            beginSelfTest(service)
            service.onStartCommand(Intent().setAction(UsageGuardService.ACTION_CANCEL_TEST), 0, 3)
            assertFalse(ServiceDiagnostics.health.value.testing)
            beginSelfTest(service)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(91))
            dispatcher.scheduler.advanceTimeBy(1_001)
            awaitMain { !ServiceDiagnostics.health.value.testing }
            assertTrue(ServiceDiagnostics.health.value.testResult!!.contains("未识别"))
            assertNull(ReflectionHelpers.getField<Any?>(service, "overlay"))
        } finally { controller.destroy() }
    }

    @Test fun `one minute of observed use starts a persisted cooldown and reblocks on return`() {
        val rule = AppRule("video.minute", "测试", sessionLimitMinutes = 1, cooldownMinutes = 1)
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            event(service, rule.packageName)
            repeat(59) {
                ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
                event(service, rule.packageName)
            }
            assertNull(ReflectionHelpers.getField<Any?>(service, "overlay"))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            event(service, rule.packageName)
            val overlay = ReflectionHelpers.getField<Any>(service, "overlay")
            assertNotNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            io {
                val saved = store.snapshots.first { state -> state.runtime.cooldowns.any { it.packageName == rule.packageName } }
                assertEquals(60_000L, saved.archive.days.sumOf { it.appUsageMillis[rule.packageName] ?: 0 })
                assertEquals(1, saved.archive.days.sumOf { it.blockedAttempts })
            }
            event(service, "home.test")
            assertNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            event(service, rule.packageName)
            assertNotNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            io { store.statsArchive.first { archive -> archive.days.sumOf { it.blockedAttempts } == 2 } }
            ShadowSettings.setCanDrawOverlays(false)
            dispatcher.scheduler.advanceTimeBy(1_001)
            awaitMain { !ServiceDiagnostics.health.value.connected }
            assertNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
        } finally { controller.destroy() }
    }

    @Test fun `real overlay shows once for 66 events and lock clears foreground`() {
        val rule = AppRule("video.test", "测试视频", sessionLimitMinutes = 1, dailyLimitMinutes = 999)
        io { store.upsertRule(rule) }
        val countBefore = io { store.todayStats.first() }.blockedAttempts
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            event(service, rule.packageName)
            ReflectionHelpers.setField(service, "sessionElapsedMillis", 60_000L)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "evaluateActivePackage")
            val overlay = ReflectionHelpers.getField<Any?>(service, "overlay")
            assertNotNull(overlay)
            assertNotNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            repeat(66) { event(service, rule.packageName) }
            io { store.todayStats.first { it.blockedAttempts > countBefore } }
            assertEquals(countBefore + 1, io { store.todayStats.first() }.blockedAttempts)
            assertNull(ServiceDiagnostics.health.value.issue)
            assertEquals(0L, ReflectionHelpers.getField<Long>(service, "sessionElapsedMillis"))
            // No reported transition means a blocked HOME attempt must not dismiss and flash.
            val scroll = ReflectionHelpers.getField<android.widget.ScrollView>(overlay, "view")
            val card = (scroll.getChildAt(0) as android.view.ViewGroup).getChildAt(0) as android.view.ViewGroup
            assertTrue(card.getChildAt(4).performClick())
            val home = shadowOf(app).nextStartedActivity
            assertTrue(home.hasCategory(Intent.CATEGORY_HOME))
            assertTrue(home.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            event(service, rule.packageName)
            assertSame(scroll, ReflectionHelpers.getField<Any>(overlay, "view"))
            assertEquals(countBefore + 1, io { store.todayStats.first() }.blockedAttempts)
            event(service, "launcher.test")
            assertNull(ReflectionHelpers.getField<Any?>(service, "activePackage"))
            assertNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            event(service, rule.packageName)
            assertNotNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            io { store.todayStats.first { it.blockedAttempts == countBefore + 2 } }
            // Changing only the reminder updates the existing window without ending cooldown.
            val current = ReflectionHelpers.getField<android.view.View>(overlay, "view")
            io { store.upsertRule(rule.copy(reminder = "继续读书")) }
            awaitMain { ReflectionHelpers.getField<android.widget.TextView>(overlay, "messageView").text == "继续读书" }
            assertSame(current, ReflectionHelpers.getField<android.view.View>(overlay, "view"))
            assertEquals(countBefore + 2, io { store.todayStats.first() }.blockedAttempts)
            io { store.upsertRule(rule.copy(sessionLimitMinutes = 2)) }
            awaitMain { ReflectionHelpers.getField<Any?>(overlay, "view") == null }
            assertTrue(io { store.runtimeState.first() }.cooldowns.none { it.packageName == rule.packageName })
            ReflectionHelpers.callInstanceMethod<Unit>(service, "evaluateActivePackage")
            assertNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            ServiceDiagnostics.activityVisible(true)
            event(service, app.packageName)
            assertNull(ReflectionHelpers.getField<Any?>(service, "activePackage"))
            ServiceDiagnostics.activityVisible(false)
            event(service, rule.packageName)
            shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(false)
            event(service, rule.packageName)
            assertNull(ReflectionHelpers.getField<Any?>(service, "activePackage"))
        } finally { controller.destroy() }
    }

    @Test fun `daily quota is recalculated after an edit and never creates a session cooldown`() {
        val rule = AppRule("video.daily", "测试应用", sessionLimitMinutes = 0, dailyLimitMinutes = 1)
        io {
            store.upsertRule(rule)
            store.addAppUsage(rule.packageName, 60_000L, java.time.LocalDate.now().atTime(12, 0)
                .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli())
            store.todayStats.first { (it.appUsageMillis[rule.packageName] ?: 0) >= 60_000L }
        }
        val before = io { store.todayStats.first() }.blockedAttempts
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            event(service, rule.packageName)
            io { store.todayStats.first { it.blockedAttempts == before + 1 } }
            val overlay = ReflectionHelpers.getField<Any>(service, "overlay")
            val hint = ReflectionHelpers.getField<android.widget.TextView>(overlay, "remainingView")
            assertTrue(hint.text.contains("明天"))
            assertTrue(io { store.runtimeState.first() }.cooldowns.none { it.packageName == rule.packageName })
            io { store.upsertRule(rule.copy(dailyLimitMinutes = 300)) }
            awaitMain { ReflectionHelpers.getField<Any?>(overlay, "view") == null }
        } finally { controller.destroy() }
    }

    @Test fun `deleting or disabling a rule also discards its pending cooldown`() = io {
        val rule = AppRule("video.remove", "测试删除")
        val date = java.time.LocalDate.now().toString()
        val until = System.currentTimeMillis() + 60_000L
        store.upsertRule(rule)
        store.recordBlock(rule, date, until)
        store.runtimeState.first { s -> s.cooldowns.any { it.packageName == rule.packageName } }
        store.upsertRule(rule.copy(enabled = false))
        store.runtimeState.first { s -> s.cooldowns.none { it.packageName == rule.packageName } }
        store.upsertRule(rule)
        store.recordBlock(rule, date, until)
        store.deleteRule(rule.packageName)
        store.recordBlock(rule, date, until)
        val current = store.snapshots.first { s -> s.rules.none { it.packageName == rule.packageName } }
        assertFalse(current.runtime.cooldowns.any { it.packageName == rule.packageName })
    }

    @Test fun `failed overlay attachment does not count or prevent later retry`() {
        allowNotifications()
        val rule = AppRule("video.failure", "测试应用", sessionLimitMinutes = 1, dailyLimitMinutes = 999)
        io { store.upsertRule(rule) }
        val before = io { store.todayStats.first() }.blockedAttempts
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            val overlayClass = Class.forName("com.nuanke.focus.monitor.BlockOverlay")
            val overlay = overlayClass.getDeclaredConstructor(Service::class.java)
                .apply { isAccessible = true }.newInstance(service)
            val manager = ReflectionHelpers.getField<WindowManager>(overlay, "windowManager")
            var attempts = 0
            val broken = object : WindowManager by manager {
                override fun addView(view: android.view.View, params: android.view.ViewGroup.LayoutParams) {
                    attempts++
                    throw IllegalArgumentException("test attachment failure")
                }
            }
            ReflectionHelpers.setField(overlay, "windowManager", broken)
            ReflectionHelpers.setField(service, "overlay", overlay)
            event(service, rule.packageName)
            ReflectionHelpers.setField(service, "sessionElapsedMillis", 60_000L)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "evaluateActivePackage")
            assertEquals(1, attempts)
            val managerAlerts = app.getSystemService(NotificationManager::class.java)
            assertNotNull(shadowOf(managerAlerts).getNotification(GuardNotifications.ALERT_ID))
            // Dismissing the alert must not trigger a fresh one during attachment retries.
            managerAlerts.cancel(GuardNotifications.ALERT_ID)
            val retryAfter = ReflectionHelpers.getField<Long>(service, "retryOverlayAfter")
            assertEquals(SystemClock.elapsedRealtime() + 5_000L, retryAfter)
            assertEquals(before, io { store.todayStats.first() }.blockedAttempts)
            assertNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            assertTrue(ServiceDiagnostics.health.value.connected)
            assertTrue(retryAfter > SystemClock.elapsedRealtime())
            ReflectionHelpers.setField(overlay, "windowManager", manager)
            // The guard uses Android elapsed time, independent of the coroutine scheduler.
            ShadowSystemClock.advanceBy(Duration.ofMillis(retryAfter - SystemClock.elapsedRealtime() - 1))
            ReflectionHelpers.callInstanceMethod<Unit>(service, "evaluateActivePackage")
            assertNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            assertEquals(before, io { store.todayStats.first() }.blockedAttempts)
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            ReflectionHelpers.callInstanceMethod<Unit>(service, "evaluateActivePackage")
            assertNotNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            io { store.todayStats.first { it.blockedAttempts > before } }
            assertEquals(before + 1, io { store.todayStats.first() }.blockedAttempts)
            assertNull(shadowOf(managerAlerts).getNotification(GuardNotifications.ALERT_ID))
        } finally { controller.destroy() }
    }

    @Test fun `guard teardown still commits its pending usage`() {
        val rule = AppRule("video.pending", "测试应用")
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(UsageGuardService::class.java).create()
        val service = controller.get()
        try {
            start(service)
            awaitRule(service, rule)
            event(service, rule.packageName)
            assertEquals(rule.packageName, ReflectionHelpers.getField<String>(service, "activePackage"))
            ReflectionHelpers.setField(service, "pendingUsageMillis", 2200L)
        } finally { controller.destroy() }
        io {
            store.statsArchive.first { archive -> archive.days.any { rule.packageName in it.appUsageMillis } }
            app.closeStore()
            val reopened = SupervisorJob()
            try {
                val saved = app.openStore(reopened).snapshots.first()
                assertEquals(listOf(rule), saved.rules)
                // A teardown near midnight can split the pending time across two dates.
                assertEquals(2200L, saved.archive.days.sumOf { it.appUsageMillis[rule.packageName] ?: 0L })
            } finally { reopened.cancelAndJoin() }
        }
    }

    @Test fun `activity startup renders without a startup recovery report`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            dispatcher.scheduler.runCurrent()
            assertNull(StartupCrashGuard.previousReport(app))
            assertTrue(ServiceDiagnostics.activityVisible)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `focus state and statistics commit once and preserve partial work`() = io {
        val before = store.statsArchive.first().days.sumOf { it.focusMillis }
        val state = FocusState(running = true, phase = FocusPhase.FOCUS, phaseEndsAtEpochMillis = System.currentTimeMillis(), totalRounds = 1)
        store.setFocusState(state)
        val done = state.copy(running = false, phase = FocusPhase.COMPLETED)
        assertTrue(store.commitFocus(state, done, listOf(FocusPeriod(state.phaseEndsAtEpochMillis, 60000, true))))
        assertFalse(store.commitFocus(state, done, listOf(FocusPeriod(state.phaseEndsAtEpochMillis, 60000, true))))
        assertEquals(before + 60000, store.statsArchive.first { it.days.sumOf { day -> day.focusMillis } == before + 60000 }.days.sumOf { it.focusMillis })
        val partial = state.copy(phaseEndsAtEpochMillis = System.currentTimeMillis() + 60000)
        store.setFocusState(partial)
        assertTrue(store.commitFocus(partial, done, listOf(FocusPeriod(System.currentTimeMillis(), 20000, false))))
        assertEquals(before + 80000, store.statsArchive.first { it.days.sumOf { day -> day.focusMillis } == before + 80000 }.days.sumOf { it.focusMillis })
    }

    @Test fun `late recovery assigns each completed period to its own day exactly once`() = io {
        val before = store.statsArchive.first().days.associateBy { it.date }
        val midnight = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val first = FocusState(running = true, phase = FocusPhase.FOCUS, phaseEndsAtEpochMillis = midnight,
            focusMinutes = 1, breakMinutes = 1, totalRounds = 2)
        val result = FocusCycle.progress(first, midnight + 125_000L)
        store.setFocusState(first)
        assertTrue(store.commitFocus(first, result.state, result.periods))
        assertFalse(store.commitFocus(first, result.state, result.periods))
        val expected = before.values.sumOf { it.focusCompletions } + 2
        val days = store.statsArchive.first { it.days.sumOf { d -> d.focusCompletions } == expected }.days
        for (date in listOf(java.time.LocalDate.now().minusDays(1), java.time.LocalDate.now())) {
            val old = before[date.toString()]
            val day = days.single { it.date == date.toString() }
            assertEquals((old?.focusMillis ?: 0L) + 60_000L, day.focusMillis)
            assertEquals((old?.focusCompletions ?: 0) + 1, day.focusCompletions)
        }
    }

    @Test fun `restore catches up instead of restarting an already finished cycle`() {
        val now = System.currentTimeMillis()
        val old = FocusState(running = true, phase = FocusPhase.FOCUS, phaseEndsAtEpochMillis = now - 180_000L,
            focusMinutes = 1, breakMinutes = 1, totalRounds = 2)
        val before = io { store.statsArchive.first() }.days
        io { store.setFocusState(old) }
        val controller = Robolectric.buildService(FocusTimerService::class.java).create()
        try {
            controller.get().onStartCommand(null, 0, 1)
            awaitMain {
                shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(1002)
                    ?.extras?.getString(android.app.Notification.EXTRA_TITLE) == "专注完成"
            }
            assertFalse(io { store.currentFocusState() }.running)
            val expected = before.sumOf { it.focusCompletions } + 2
            val stats = io { store.statsArchive.first { it.days.sumOf { d -> d.focusCompletions } == expected } }
            assertEquals(before.sumOf { it.focusMillis } + 120_000L, stats.days.sumOf { it.focusMillis })
        } finally { controller.destroy() }
    }

    @Test fun `timer start duplicate start and stop persist and notify`() {
        io { store.setFocusState(FocusState()) }
        val controller = Robolectric.buildService(FocusTimerService::class.java).create()
        val service = controller.get()
        val start = Intent(app, FocusTimerService::class.java).setAction(FocusTimerService.ACTION_START)
            .putExtra(FocusTimerService.EXTRA_FOCUS_MINUTES, 1)
        try {
            service.onStartCommand(start, 0, 1)
            awaitMain { ReflectionHelpers.getField<FocusState>(service, "state").running }
            val initial = io { store.focusState.first { it.running } }
            val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
            awaitMain { notifications.getNotification(1001)?.`when` == initial.phaseEndsAtEpochMillis }
            val notice = notifications.getNotification(1001)
            assertTrue(notice.extras.getBoolean(android.app.Notification.EXTRA_SHOW_CHRONOMETER))
            assertTrue(notice.extras.getBoolean(android.app.Notification.EXTRA_CHRONOMETER_COUNT_DOWN))
            assertEquals(android.app.Notification.VISIBILITY_PRIVATE, notice.visibility)
            service.onStartCommand(start, 0, 2)
            dispatcher.scheduler.runCurrent()
            assertEquals(initial, io { store.focusState.first() })
            // Robolectric uptime is virtual, but Java wall time is real. Backdate the persisted phase.
            val backdated = initial.copy(phaseEndsAtEpochMillis = System.currentTimeMillis() + 39_000)
            io { store.setFocusState(backdated) }
            service.onStartCommand(Intent().setAction(FocusTimerService.ACTION_STOP), 0, 3)
            awaitMain { !ReflectionHelpers.getField<FocusState>(service, "state").running }
            val stopped = io { store.focusState.first { !it.running } }
            assertEquals(FocusPhase.COMPLETED, stopped.phase)
            assertTrue(io { store.statsArchive.first() }.days.sumOf { it.focusMillis } >= 20000)
            awaitMain {
                shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(1002)
                    ?.extras?.getString(android.app.Notification.EXTRA_TITLE) == "专注已结束"
            }
        } finally { controller.destroy() }
    }

    @Test fun `diagnostic excludes exception messages and user content`() {
        ServiceDiagnostics.error(app, "测试操作", IllegalStateException("secret chat device identifier"))
        val report = ServiceDiagnostics.report(app)
        assertFalse(report.contains("secret chat"))
        assertTrue(report.contains("IllegalStateException"))
        assertTrue(report.contains("Android API"))
    }
}
