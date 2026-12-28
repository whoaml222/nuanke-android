package com.nuanke.focus.monitor

import android.app.Service
import android.os.Build
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.nuanke.focus.R
import com.nuanke.focus.domain.BlockReason
import com.nuanke.focus.domain.RuleDecision
import android.hardware.display.DisplayManager
import android.view.Display

internal fun Service.guardWindowContext() = if (Build.VERSION.SDK_INT >= 30) {
    val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
} else this

internal class BlockOverlay(private val service: Service) {
    private val windowContext = service.guardWindowContext()
    private val windowManager = windowContext.getSystemService(WindowManager::class.java)
    private var homeHint: TextView? = null

    fun showHomeHint() { homeHint?.visibility = View.VISIBLE }
    private var view: View? = null
    private var packageName: String? = null
    private var messageView: TextView? = null
    private var remainingView: TextView? = null

    /** Refresh text in place, without reattaching the overlay or recording another entry. */
    fun update(message: String, decision: RuleDecision.Block) {
        val remaining = (decision.untilEpochMillis - System.currentTimeMillis()).coerceAtLeast(1L)
        val minutes = (remaining - 1) / 60_000 + 1
        val hint = when (decision.reason) {
            BlockReason.FOCUS -> "本轮专注还剩约 $minutes 分钟"
            BlockReason.DAILY_LIMIT -> "今天的使用时间已用完，明天再来吧"
            BlockReason.SESSION_LIMIT, BlockReason.COOLDOWN -> service.getString(R.string.block_remaining, minutes)
        }
        messageView?.let { if (it.text != message) it.text = message }
        remainingView?.let { if (it.text != hint) it.text = hint }
    }

    fun isShowingFor(candidate: String?): Boolean = view != null && candidate == packageName

    fun show(
        packageName: String,
        appLabel: String,
        message: String,
        decision: RuleDecision.Block?,
        onStop: () -> Unit,
        onConfirm: () -> Unit,
    ) {
        if (isShowingFor(packageName)) return
        dismiss()
        this.packageName = packageName

        val density = windowContext.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }

        val uiContext = android.view.ContextThemeWrapper(windowContext, R.style.Theme_Nuanke)
        val root = LinearLayout(uiContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(40), dp(28), dp(40))
            setBackgroundColor(Color.argb(248, 255, 247, 238))
        }
        val card = LinearLayout(uiContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(26), dp(28), dp(26), dp(24))
            background = rounded(Color.rgb(255, 253, 249), 28)
            elevation = dp(8).toFloat()
        }
        val eyebrow = TextView(uiContext).apply {
            text = "给自己一个温柔的停顿"
            setTextColor(Color.rgb(102, 122, 85))
            textSize = 14f
        }
        val title = TextView(uiContext).apply {
            text = if (decision == null) "已连续计时 10 秒" else service.getString(R.string.block_title, appLabel)
            setTextColor(Color.rgb(63, 52, 44))
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
        }
        val body = TextView(uiContext).apply {
            text = message
            setTextColor(Color.rgb(102, 87, 75))
            textSize = 17f
            gravity = Gravity.CENTER
        }
        val remaining = TextView(uiContext).apply {
            setTextColor(Color.rgb(102, 122, 85))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(18))
        }
        val button = Button(uiContext).apply {
            text = if (decision == null) "看到了，结束自测" else "知道了，去学习"
            isAllCaps = false
            textSize = 16f
            setTextColor(Color.WHITE)
            background = rounded(Color.rgb(173, 73, 37), 18)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            setOnClickListener { onConfirm() }
        }
        val hint = TextView(uiContext).apply {
            text = "如未跳转，请用系统手势返回桌面。"
            setTextColor(Color.rgb(102, 87, 75))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
            visibility = View.GONE
        }
        val stop = Button(uiContext, null, android.R.attr.borderlessButtonStyle).apply {
            text = "停止应用守护"
            setTextColor(Color.rgb(102, 87, 75))
            setOnClickListener { onStop() }
        }
        card.addView(eyebrow)
        card.addView(title)
        card.addView(body)
        card.addView(remaining)
        button.minimumHeight = dp(56)
        card.addView(button, LinearLayout.LayoutParams(-1, -2))
        card.addView(hint)
        root.addView(card, LinearLayout.LayoutParams(-1, -2))
        root.addView(stop)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.CENTER }
        val scroll = ScrollView(uiContext).apply {
            isFillViewport = true
            addView(root)
        }
        windowManager.addView(scroll, params)
        homeHint = hint
        view = scroll
        messageView = body
        remainingView = remaining
        if (decision == null) {
            remaining.text = "自测不会开启冷静期，也不会增加拦截次数。"
        } else {
            update(message, decision)
        }
    }

    fun dismiss() {
        view?.let { runCatching { windowManager.removeView(it) } }
        homeHint = null
        view = null
        messageView = null
        remainingView = null
        packageName = null
    }
}
