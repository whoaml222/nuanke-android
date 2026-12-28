package com.nuanke.focus.monitor

import android.app.Service
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.nuanke.focus.diagnostics.ServiceDiagnostics
import com.nuanke.focus.domain.usageLabel

/** A visible, optional progress display. It never handles gestures or reads other windows. */
internal class GuardTimerBadge(private val service: Service) {
    private var view: TextView? = null
    private var manager: WindowManager? = null
    private var failed = false
    private val context by lazy { service.guardWindowContext() }

    fun render(elapsed: Long, test: Boolean, remaining: Long?) {
        if (failed) return
        val label = when {
            test -> "自测  ${seconds(GuardSelfTest.TEST_LENGTH - elapsed)} 秒"
            remaining != null -> "剩余  ${usageLabel(seconds(remaining) * 1_000)}"
            else -> "已用  ${usageLabel(elapsed)}"
        }
        try {
            val badge = view ?: attach(label)
            if (badge.text != label) badge.text = label
        } catch (_: RuntimeException) {
            dismiss()
            failed = true
            ServiceDiagnostics.timerProblem(true)
        }
    }

    private fun seconds(millis: Long) = (millis.coerceAtLeast(1L) - 1) / 1_000 + 1

    private fun attach(label: String): TextView {
        fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
        val badge = TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.rgb(64, 84, 57))
                cornerRadius = dp(24).toFloat()
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(70)
            alpha = 0.76f
        }
        val wm = context.getSystemService(WindowManager::class.java)
        wm.addView(badge, params)
        manager = wm
        view = badge
        ServiceDiagnostics.timerProblem(false)
        return badge
    }

    fun dismiss() {
        view?.let { runCatching { manager?.removeView(it) } }
        view = null
        manager = null
        failed = false
    }
}
