package com.nuanke.focus

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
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
import com.nuanke.focus.monitor.FocusGuardAccessibilityService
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
@Config(sdk = [28, 34], application = ServiceTestApplication::class)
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
    private fun awaitRule(service: FocusGuardAccessibilityService, rule: AppRule) {
        assertSame(app, service.application)
        assertEquals(listOf(rule), io { store.rules.first { it.isNotEmpty() } })
        awaitMain {
            ServiceDiagnostics.health.value.ready &&
                ReflectionHelpers.getField<com.nuanke.focus.data.StoreSnapshot?>(service, "snapshot")
                    ?.rules?.contains(rule) == true
        }
    }

    private fun event(service: FocusGuardAccessibilityService, pkg: String) {
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply { packageName = pkg })
    }

    @Test fun `system permission handles short and full component names`() {
        val component = ComponentName(app, FocusGuardAccessibilityService::class.java)
        listOf(component.flattenToString(), component.flattenToShortString()).forEach {
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "other/.Service:$it")
            assertTrue(ServiceDiagnostics.enabled(app))
        }
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "other/.Service")
        assertFalse(ServiceDiagnostics.enabled(app))
    }

    @Test fun `guard connects reconnects and unbinds without disabling itself`() {
        val controller = Robolectric.buildService(FocusGuardAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            repeat(2) {
                ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
                awaitMain { ServiceDiagnostics.health.value.ready }
                assertTrue(ServiceDiagnostics.health.value.connected)
                assertNull(ServiceDiagnostics.health.value.issue)
                service.onUnbind(Intent())
                assertFalse(ServiceDiagnostics.health.value.connected)
            }
        } finally { controller.destroy() }
    }

    @Test fun `real overlay shows once for 66 events and lock clears foreground`() {
        val rule = AppRule("video.test", "测试视频", sessionLimitMinutes = 1, dailyLimitMinutes = 999)
        io { store.upsertRule(rule) }
        val countBefore = io { store.todayStats.first() }.blockedAttempts
        val controller = Robolectric.buildService(FocusGuardAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            awaitRule(service, rule)
            event(service, rule.packageName)
            ReflectionHelpers.setField(service, "sessionElapsedMillis", 60_000L)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "evaluateActivePackage")
            val overlay = ReflectionHelpers.getField<Any?>(service, "overlay")
            assertNotNull(overlay)
            assertNotNull(ReflectionHelpers.getField<Any?>(overlay, "view"))
            repeat(66) { event(service, app.packageName); event(service, rule.packageName) }
            io { store.todayStats.first { it.blockedAttempts > countBefore } }
            assertEquals(countBefore + 1, io { store.todayStats.first() }.blockedAttempts)
            assertNull(ServiceDiagnostics.health.value.issue)
            assertEquals(0L, ReflectionHelpers.getField<Long>(service, "sessionElapsedMillis"))
            // Some launchers skip the Home event. Returning to the same app is still a new entry.
            val scroll = ReflectionHelpers.getField<android.widget.ScrollView>(overlay, "view")
            val card = (scroll.getChildAt(0) as android.view.ViewGroup).getChildAt(0) as android.view.ViewGroup
            assertTrue(card.getChildAt(card.childCount - 1).performClick())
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
            assertEquals(app.packageName, ReflectionHelpers.getField<String>(service, "activePackage"))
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
        val controller = Robolectric.buildService(FocusGuardAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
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
        val rule = AppRule("video.failure", "测试应用", sessionLimitMinutes = 1, dailyLimitMinutes = 999)
        io { store.upsertRule(rule) }
        val before = io { store.todayStats.first() }.blockedAttempts
        val controller = Robolectric.buildService(FocusGuardAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            awaitRule(service, rule)
            val overlayClass = Class.forName("com.nuanke.focus.monitor.BlockOverlay")
            val overlay = overlayClass.getDeclaredConstructor(android.accessibilityservice.AccessibilityService::class.java)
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
        } finally { controller.destroy() }
    }

    @Test fun `guard teardown still commits its pending usage`() {
        val rule = AppRule("video.pending", "测试应用")
        io { store.upsertRule(rule) }
        val controller = Robolectric.buildService(FocusGuardAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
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
