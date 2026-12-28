package com.nuanke.focus.monitor

import android.os.SystemClock
import com.nuanke.focus.diagnostics.ServiceDiagnostics
import com.nuanke.focus.domain.usageLabel

/** Observe one real visit. A search timeout must never cancel an active timer. */
internal class GuardSelfTest(
    private val service: UsageGuardService,
    private val notifications: GuardNotifications,
    private val stop: () -> Unit,
) {
    private enum class Phase { IDLE, SEARCHING, TIMING, SHOWING }

    private var phase = Phase.IDLE
    private var findBy = 0L
    private var dismissAt = 0L
    private var window: BlockOverlay? = null
    private var notice = false
    private var delayMessage = ""
    private var interrupted = false
    val active get() = phase != Phase.IDLE
    val waitingForLimit get() = phase == Phase.SEARCHING || phase == Phase.TIMING
    val counting get() = phase == Phase.TIMING

    fun start() {
        if (active) return
        ServiceDiagnostics.resetTestMetrics()
        phase = Phase.SEARCHING
        findBy = SystemClock.elapsedRealtime() + 90_000
        interrupted = false
        delayMessage = ""
        notice = false
        ServiceDiagnostics.testResult("请在 90 秒内打开清单中已启用的应用。看见「自测」倒计时后，连续使用 10 秒。", true)
    }

    fun checkTimeout() {
        val now = SystemClock.elapsedRealtime()
        when (phase) {
            Phase.SHOWING -> if (now >= dismissAt) unconfirmed()
            Phase.SEARCHING -> if (now >= findBy) {
                val gap = ServiceDiagnostics.health.value.longestGapMillis
                finish(when {
                    gap >= 5_000L -> "后台检查中断 ${usageLabel(gap)}，无法确认使用时长。请检查后台耗电管理。"
                    interrupted -> "自测已结束，期间切换了应用。"
                    else -> "未识别到受限应用，请检查清单开关和使用情况权限。"
                })
            }
            Phase.IDLE, Phase.TIMING -> Unit
        }
    }

    fun observe(elapsed: Long) {
        if (!waitingForLimit) return
        if (phase == Phase.SEARCHING) {
            // A delayed poll can still confirm a launch inside the search window.
            if (SystemClock.elapsedRealtime() - elapsed > findBy) {
                checkTimeout()
                return
            }
            phase = Phase.TIMING
        }
        if (elapsed < TEST_LENGTH) {
            ServiceDiagnostics.testResult("已识别应用，连续计时 ${usageLabel(elapsed)} / 10 秒。", true)
            return
        }
        val late = elapsed - TEST_LENGTH
        delayMessage = if (late >= 2_000L) "提醒延迟 ${usageLabel(late)}。" else ""
        notice = runCatching { notifications.remind(test = true) }.getOrDefault(false)
        try {
            val overlay = BlockOverlay(service)
            val body = if (delayMessage.isEmpty()) "计时已到，请确认你看到了这条提醒。"
                else "${delayMessage}请检查暖刻的后台耗电设置。"
            overlay.show("", "", body, null,
                onStop = stop,
                onConfirm = {
                    val result = if (delayMessage.isEmpty()) "自测通过，已确认看到 10 秒弹窗。" else "已确认看到弹窗。$delayMessage"
                    finish(result + noticeResult())
                })
            window = overlay
            phase = Phase.SHOWING
            dismissAt = SystemClock.elapsedRealtime() + 15_000
            ServiceDiagnostics.testResult("${delayMessage}已请求显示弹窗，等待确认。" + noticeResult(), true)
        } catch (error: RuntimeException) {
            ServiceDiagnostics.error(service, "测试弹窗", error)
            finish("${delayMessage}已计满 10 秒，弹窗未能打开。" + noticeResult())
        }
    }

    fun onExit(elapsed: Long = 0L) {
        when {
            phase == Phase.SHOWING -> unconfirmed()
            !waitingForLimit -> return
            elapsed >= TEST_LENGTH -> finish(
                "已使用 ${usageLabel(elapsed)}。后台复查时已离开应用，错过了 10 秒提醒。请检查后台耗电管理。")
            phase == Phase.TIMING -> {
                phase = Phase.SEARCHING
                interrupted = true
                ServiceDiagnostics.testResult("本次计时 ${usageLabel(elapsed)}。请重新打开清单中的应用，连续使用 10 秒。", true)
                checkTimeout()
            }
        }
    }

    private fun unconfirmed() = finish("${delayMessage}已计满 10 秒并请求显示弹窗，未收到确认。" + noticeResult())

    private fun noticeResult() = if (notice) "已请求发送通知。" else "通知未发送，请检查通知设置。"

    fun finish(message: String) {
        if (!active) return
        phase = Phase.IDLE
        window?.dismiss()
        window = null
        ServiceDiagnostics.testResult(message)
    }

    companion object {
        const val TEST_LENGTH = 10_000L
    }
}
