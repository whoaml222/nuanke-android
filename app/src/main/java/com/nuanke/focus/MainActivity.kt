package com.nuanke.focus

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.graphics.Typeface
import android.view.Gravity
import android.widget.Button as AndroidButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.LinearProgressIndicator
import com.nuanke.focus.domain.ReviewWeek
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import com.nuanke.focus.ui.WarmIcons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuanke.focus.data.AppRule
import com.nuanke.focus.data.AppStore
import com.nuanke.focus.data.DayStats
import com.nuanke.focus.data.FocusPhase
import com.nuanke.focus.data.FocusState
import com.nuanke.focus.focus.FocusTimerService
import com.nuanke.focus.monitor.safetyPackages
import com.nuanke.focus.monitor.GuardAccess
import com.nuanke.focus.monitor.GuardDeadline
import com.nuanke.focus.monitor.GuardNotifications
import com.nuanke.focus.domain.usageLabel
import com.nuanke.focus.monitor.UsageGuardService
import com.nuanke.focus.diagnostics.ServiceDiagnostics
import com.nuanke.focus.diagnostics.GuardHealth
import com.nuanke.focus.ui.theme.NuankeTheme
import com.nuanke.focus.update.ReleaseMetadata
import com.nuanke.focus.update.DownloadResult
import com.nuanke.focus.update.ManualUpdater
import com.nuanke.focus.update.ReleaseInfo
import com.nuanke.focus.update.UpdateCheckResult
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onStart() {
        super.onStart()
        ServiceDiagnostics.activityVisible(this, true)
    }

    override fun onStop() {
        ServiceDiagnostics.activityVisible(this, false)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        StartupCrashGuard.previousReport(this)?.let { report ->
            showStartupRecovery(report)
            return
        }

        StartupCrashGuard.beginStartup(this)
        runCatching {
            enableEdgeToEdge()
            val store = (application as? NuankeApplication)?.store ?: AppStore(applicationContext)
            setContent {
                NuankeTheme {
                    NuankeApp(store, this@MainActivity)
                }
            }
        }.onFailure { error ->
            StartupCrashGuard.recordStartupFailure(this, error)
            showStartupRecovery(StartupCrashGuard.previousReport(this).orEmpty())
        }
    }

    private fun showStartupRecovery(report: String) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(36), dp(24), dp(36))
            setBackgroundColor(AndroidColor.rgb(255, 248, 240))
        }
        content.addView(TextView(this).apply {
            text = "暖刻遇到了一点启动问题"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(AndroidColor.rgb(69, 55, 46))
        })
        content.addView(TextView(this).apply {
            text = "诊断只保存在这台手机里，不会自动上传。你可以复制后发给开发者，或清除记录再试一次。"
            textSize = 16f
            setTextColor(AndroidColor.rgb(102, 87, 75))
            setPadding(0, dp(12), 0, dp(18))
        })
        content.addView(AndroidButton(this).apply {
            text = "清除记录并重试"
            isAllCaps = false
            setOnClickListener {
                StartupCrashGuard.clear(this@MainActivity)
                recreate()
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        content.addView(AndroidButton(this).apply {
            text = "复制诊断信息"
            isAllCaps = false
            setOnClickListener {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("暖刻启动诊断", report))
                Toast.makeText(this@MainActivity, "诊断信息已复制", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        content.addView(TextView(this).apply {
            text = report.ifBlank { "没有读取到诊断详情，请清除记录后重试。" }
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(AndroidColor.rgb(69, 55, 46))
            setPadding(0, dp(20), 0, 0)
            gravity = Gravity.START
            setTextIsSelectable(true)
        })
        setContentView(ScrollView(this).apply { addView(content) })
    }
}

private enum class MainTab { TODAY, RULES, DIARY, STATS, SETTINGS }

private enum class FocusValueKind(
    val title: String,
    val suffix: String,
    val range: IntRange,
) {
    FOCUS("专注时长", "分钟", 1..180),
    BREAK("休息时长", "分钟", 1..60),
    ROUNDS("专注轮数", "轮", 1..12),
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun NuankeApp(store: AppStore, activity: ComponentActivity) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val rules by store.rules.collectAsStateWithLifecycle(initialValue = emptyList())
    val today by store.todayStats.collectAsStateWithLifecycle(initialValue = DayStats(""))
    val history by store.statsArchive.collectAsStateWithLifecycle(initialValue = com.nuanke.focus.data.StatsArchive())
    val focus by store.focusState.collectAsStateWithLifecycle(initialValue = FocusState())
    val draft = remember { FocusDraft() }
    var selectedTab by remember { mutableStateOf(MainTab.TODAY) }
    val diaryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val destination = result.data?.getStringExtra("destination")
        selectedTab = MainTab.entries.firstOrNull { it.name == destination && it != MainTab.DIARY } ?: MainTab.TODAY
    }
    val openDiary = { diaryLauncher.launch(Intent(context, com.nuanke.focus.diary.DiaryActivity::class.java)) }
    var access by remember { mutableStateOf(GuardAccess.read(context)) }
    val guardHealth by ServiceDiagnostics.health.collectAsStateWithLifecycle()
    val guardReady = access.granted && guardHealth.connected && guardHealth.ready &&
        (guardHealth.observing || rules.none { it.enabled })
    var pendingRelease by remember { mutableStateOf<ReleaseInfo?>(null) }
    var requestedRelease by remember { mutableStateOf<ReleaseInfo?>(null) }
    var checked by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (BuildConfig.BUILD_TYPE == "release") LaunchedEffect(activity) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!checked) {
                val result = ManualUpdater(activity.applicationContext).checkLatest()
                checked = true
                if (result is UpdateCheckResult.Available) pendingRelease = result.release
            }
        }
    }
    pendingRelease?.let { release ->
        AlertDialog(onDismissRequest = { pendingRelease = null },
            title = { Text("发现暖刻 ${release.version}") },
            text = { Text(release.notes.take(320), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { Button(onClick = {
                pendingRelease = null
                requestedRelease = release
                selectedTab = MainTab.SETTINGS
            }) { Text("下载并校验") } },
            dismissButton = { TextButton(onClick = { pendingRelease = null }) { Text("稍后") } })
    }
    val openGuard = { selectedTab = MainTab.SETTINGS }

    LaunchedEffect(activity) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            access = GuardAccess.read(context)
            if (GuardAccess.requested(context)) {
                if (!access.granted) {
                    stopGuard(context)
                } else if (!ServiceDiagnostics.health.value.connected) {
                    startGuard(context)
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        StartupCrashGuard.markStartupComplete(activity)
    }

    LaunchedEffect(activity, focus.running) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (focus.running && !FocusTimerService.active) {
                launchSafely(context, "恢复专注") {
                    ContextCompat.startForegroundService(context, Intent(context, FocusTimerService::class.java))
                }
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(title = { Text(if (selectedTab == MainTab.SETTINGS) "设置" else context.getString(R.string.app_name)) },
                navigationIcon = { if (selectedTab == MainTab.SETTINGS) IconButton(onClick = { selectedTab = MainTab.TODAY }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") } },
                actions = { if (selectedTab != MainTab.SETTINGS) IconButton(onClick = { selectedTab = MainTab.SETTINGS }) { Icon(Icons.Rounded.Settings, "设置") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f)) {
                TabItem(MainTab.TODAY, selectedTab, "今天", Icons.Rounded.Home) { selectedTab = it }
                TabItem(MainTab.RULES, selectedTab, "限制", WarmIcons.Shield) { selectedTab = it }
                TabItem(MainTab.DIARY, selectedTab, "随记", WarmIcons.Diary) { openDiary() }
                TabItem(MainTab.STATS, selectedTab, "回顾", WarmIcons.Chart) { selectedTab = it }
            }
        },
    ) { padding ->
        when (selectedTab) {
            MainTab.TODAY -> TodayScreen(padding, rules, today, focus, guardReady, draft, openDiary, openGuard)
            MainTab.DIARY -> Unit
            MainTab.RULES -> RulesScreen(padding, store, rules, today, guardReady, openGuard)
            MainTab.STATS -> StatsScreen(padding, rules, today, history.days)
            MainTab.SETTINGS -> SettingsScreen(padding, access, guardHealth, rules.any { it.enabled }, requestedRelease) { requestedRelease = null }
        }
    }
}

@Composable
private fun RowScope.TabItem(
    tab: MainTab,
    selected: MainTab,
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onSelect: (MainTab) -> Unit,
) {
    NavigationBarItem(
        selected = tab == selected,
        onClick = { onSelect(tab) },
        icon = { Icon(icon, contentDescription = null) },
        label = { Text(label) },
        colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.primaryContainer),
    )
}

// Keep the draft across tabs, never write the private task to saved-instance state.
private class FocusDraft {
    val task = mutableStateOf("")
    val focus = mutableIntStateOf(25)
    val rest = mutableIntStateOf(5)
    val rounds = mutableIntStateOf(4)
}

@Composable
private fun TodayScreen(
    padding: PaddingValues,
    rules: List<AppRule>,
    today: DayStats,
    focus: FocusState,
    guardReady: Boolean,
    draft: FocusDraft,
    openDiary: () -> Unit,
    openGuard: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var task by draft.task
    var focusMinutes by draft.focus
    var breakMinutes by draft.rest
    var rounds by draft.rounds
    var customValueKind by remember { mutableStateOf<FocusValueKind?>(null) }
    var pendingStart by remember { mutableStateOf<Intent?>(null) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingStart?.let { launchSafely(context, "开始专注") { ContextCompat.startForegroundService(context, it) } }
        pendingStart = null
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            WarmCard(container = MaterialTheme.colorScheme.secondaryContainer) {
                val date = java.time.LocalDate.now()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${date.monthValue} 月 ${date.dayOfMonth} 日  ·  星期${"一二三四五六日"[date.dayOfWeek.value - 1]}",
                        Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    Button(onClick = openDiary) {
                        Icon(WarmIcons.Diary, null, Modifier.size(18.dp))
                        Spacer(Modifier.size(6.dp))
                        Text("写随记")
                    }
                }
                Text(durationLabel(today.focusMillis), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                Text("今日专注  ·  已完成 ${today.focusCompletions} 轮", style = MaterialTheme.typography.bodyMedium)
                if (BuildConfig.BUILD_TYPE == "preview") Text("体验版的数据独立保存。")
            }
        }
        if (!guardReady) {
            item {
                WarmCard(container = MaterialTheme.colorScheme.primaryContainer) {
                    Text("应用守护尚未就绪", fontWeight = FontWeight.Bold)
                    Text("计时和随记照常可用。开启应用守护后，超时会弹出提醒。")
                    FilledTonalButton(onClick = openGuard) {
                        Text("设置应用守护")
                    }
                }
            }
        }
        item {
            WarmCard {
                Text(if (focus.running) "这一轮正在生长" else "开始一个专注周期", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                if (focus.running) {
                    ActiveFocus(focus, guardReady) {
                        launchSafely(context, "结束专注") {
                            context.startService(Intent(context, FocusTimerService::class.java).setAction(FocusTimerService.ACTION_STOP))
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = task,
                        onValueChange = { task = it.take(40) },
                        label = { Text("此刻要完成什么？") },
                        placeholder = { Text("例如：背一组单词") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.48f),
                        shape = RoundedCornerShape(22.dp),
                    ) {
                        Column {
                            FocusSettingRow(
                                title = "专注",
                                selected = focusMinutes,
                                values = listOf(15, 25, 40, 50),
                                onSelect = { focusMinutes = it },
                                onCustom = { customValueKind = FocusValueKind.FOCUS },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                            FocusSettingRow(
                                title = "休息",
                                selected = breakMinutes,
                                values = listOf(5, 10, 15),
                                onSelect = { breakMinutes = it },
                                onCustom = { customValueKind = FocusValueKind.BREAK },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                            FocusSettingRow(
                                title = "轮数",
                                selected = rounds,
                                values = listOf(1, 2, 4, 6),
                                suffix = "轮",
                                onSelect = { rounds = it },
                                onCustom = { customValueKind = FocusValueKind.ROUNDS },
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    val targets = if (guardReady) rules.filter(AppRule::enabled).map(AppRule::packageName) else emptyList()
                    val study = focusMinutes * rounds
                    val rest = breakMinutes * (rounds - 1)
                    Text("专注 $study 分钟" + if (rest > 0) " · 休息 $rest 分钟" else " · 单轮无休息",
                        fontWeight = FontWeight.Medium)
                    Text(
                        if (targets.isEmpty()) "本次仅计时，不额外拦截应用。"
                        else "专注时拦截 ${targets.size} 个应用，休息时只保留原有用时限制。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val intent = Intent(context, FocusTimerService::class.java).apply {
                                action = FocusTimerService.ACTION_START
                                putExtra(FocusTimerService.EXTRA_TASK, task)
                                putExtra(FocusTimerService.EXTRA_FOCUS_MINUTES, focusMinutes)
                                putExtra(FocusTimerService.EXTRA_BREAK_MINUTES, breakMinutes)
                                putExtra(FocusTimerService.EXTRA_ROUNDS, rounds)
                                putStringArrayListExtra(
                                    FocusTimerService.EXTRA_BLOCKED_PACKAGES,
                                    ArrayList(targets),
                                )
                            }
                            if (Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) {
                                pendingStart = intent
                                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                launchSafely(context, "开始专注") { ContextCompat.startForegroundService(context, intent) }
                            }
                        },
                    ) {
                        Icon(WarmIcons.Sprout, contentDescription = null)
                        Spacer(Modifier.size(8.dp))
                        Text(if (targets.isEmpty()) "开始计时" else "开始专注")
                    }
                }
            }
        }
    }

    customValueKind?.let { kind ->
        val current = when (kind) {
            FocusValueKind.FOCUS -> focusMinutes
            FocusValueKind.BREAK -> breakMinutes
            FocusValueKind.ROUNDS -> rounds
        }
        CustomFocusValueDialog(
            kind = kind,
            current = current,
            onDismiss = { customValueKind = null },
            onConfirm = { value ->
                when (kind) {
                    FocusValueKind.FOCUS -> focusMinutes = value
                    FocusValueKind.BREAK -> breakMinutes = value
                    FocusValueKind.ROUNDS -> rounds = value
                }
                customValueKind = null
            },
        )
    }
}

@Composable
private fun ActiveFocus(state: FocusState, guardReady: Boolean, onStop: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.phaseEndsAtEpochMillis) {
        while (state.running) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val remaining = (state.phaseEndsAtEpochMillis - now).coerceAtLeast(0)
    val phase = if (state.phase == FocusPhase.BREAK) "休息" else "专注"
    Text("$phase · 第 ${state.currentRound}/${state.totalRounds} 轮", color = MaterialTheme.colorScheme.secondary, fontWeight = FontWeight.Bold)
    Text(formatDuration(remaining), style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    val duration = (if (state.phase == FocusPhase.BREAK) state.breakMinutes else state.focusMinutes).coerceAtLeast(1) * 60_000L
    LinearProgressIndicator(progress = { (1f - remaining.toFloat() / duration).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    if (!guardReady || state.blockedPackages.isEmpty()) {
        Text("仅计时 · 未启用专注拦截", style = MaterialTheme.typography.bodySmall)
    }
    Text(state.taskLabel.ifBlank { "此刻的一件事" }, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(10.dp))
    OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("结束本次专注") }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun FocusSettingRow(
    title: String,
    selected: Int,
    values: List<Int>,
    suffix: String = "分钟",
    onSelect: (Int) -> Unit,
    onCustom: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), fontWeight = FontWeight.Bold)
            TextButton(onClick = onCustom) { Text("$selected$suffix  ·  自定义") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            values.forEach { value ->
                SettingChip(label = "$value", selected = value == selected, onClick = { onSelect(value) })
            }
        }
    }
}

@Composable
private fun SettingChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        shape = CircleShape,
        modifier = Modifier.selectable(selected, role = Role.RadioButton, onClick = onClick),
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        )
    }
}

@Composable
private fun CustomFocusValueDialog(
    kind: FocusValueKind,
    current: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var input by remember(kind, current) { mutableStateOf(current.toString()) }
    val value = input.toIntOrNull()
    val valid = value != null && value in kind.range
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义${kind.title}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it.filter(Char::isDigit).take(3) },
                    label = { Text(kind.title) },
                    suffix = { Text(kind.suffix) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = input.isNotEmpty() && !valid,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "可设置 ${kind.range.first}–${kind.range.last}${kind.suffix}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (input.isNotEmpty() && !valid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onConfirm(checkNotNull(value)) }) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun RulesScreen(
    padding: PaddingValues, store: AppStore, rules: List<AppRule>, today: DayStats,
    guardReady: Boolean, openGuard: () -> Unit,
) {
    var deleting by remember { mutableStateOf<AppRule?>(null) }
    var chooseApp by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<AppRule?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("限制清单", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            if (guardReady) {
                Text("守护已启动 · 已启用 ${rules.count { it.enabled }} 个应用", color = MaterialTheme.colorScheme.secondary)
            } else {
                Text("可以先编辑清单，开启守护后才会计时和提醒。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = openGuard) { Text("设置应用守护") }
            }
            Spacer(Modifier.height(12.dp))
            Button(onClick = { chooseApp = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(Modifier.size(8.dp))
                Text("添加需要限制的应用")
            }
        }
        if (rules.isEmpty()) {
            item { WarmCard { Text("还没有限制应用。可以先从最容易让你分心的一个开始。") } }
        }
        items(rules, key = AppRule::packageName) { rule ->
            WarmCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppInitial(rule.appLabel)
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(rule.appLabel, fontWeight = FontWeight.Bold)
                        Text(
                            when {
                                !rule.enabled -> "已暂停"
                                rule.sessionLimitMinutes == 0 -> "仅限制每日累计用时"
                                else -> "连续 ${rule.sessionLimitMinutes} 分钟后休息 ${rule.cooldownMinutes} 分钟"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = rule.enabled, onCheckedChange = { store.enqueue { store.upsertRule(rule.copy(enabled = it)) } })
                }
                val used = today.appUsageMillis[rule.packageName] ?: 0L
                val limit = rule.dailyLimitMinutes * 60_000L
                if (limit > 0 && rule.enabled) {
                    LinearProgressIndicator(
                        progress = { (used.toFloat() / limit).coerceIn(0f, 1f) },
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val quota = if (limit > 0) " / ${rule.dailyLimitMinutes} 分钟" else ""
                    Text("今日 ${usageLabel(used)}$quota", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    IconButton(onClick = { editing = rule }) { Icon(Icons.Rounded.Edit, contentDescription = "编辑") }
                    IconButton(onClick = { deleting = rule }) {
                        Icon(Icons.Rounded.Delete, contentDescription = "删除")
                    }
                }
            }
        }
    }
    deleting?.let { rule ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("移除${rule.appLabel}的限制？") },
            text = { Text("冷静期将结束，已记录的使用时间会保留。") },
            confirmButton = { TextButton(onClick = {
                store.enqueue { store.deleteRule(rule.packageName) }
                deleting = null
            }) { Text("移除") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
        )
    }
    if (chooseApp) {
        AppPickerDialog(
            excluded = remember(rules) { rules.mapTo(mutableSetOf(), AppRule::packageName) },
            onDismiss = { chooseApp = false },
            onChoose = {
                chooseApp = false
                editing = AppRule(it.packageName, it.label)
            },
        )
    }
    editing?.let { rule ->
        RuleEditorDialog(
            initial = rule,
            onDismiss = { editing = null },
            onSave = { store.enqueue { store.upsertRule(it) }; editing = null },
        )
    }
}

@Composable
private fun StatsScreen(padding: PaddingValues, rules: List<AppRule>, today: DayStats, history: List<DayStats>) {
    val totalUsage = today.appUsageMillis.values.sum()
    val recentDays = remember(history, today) { ReviewWeek.days(today, history) }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("今天的回顾", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text("记录只留在这台手机里。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard("专注", durationLabel(today.focusMillis), MaterialTheme.colorScheme.secondary, Modifier.weight(1f))
                MetricCard("完成", "${today.focusCompletions} 轮", MaterialTheme.colorScheme.primary, Modifier.weight(1f))
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricCard("受限应用", usageLabel(totalUsage), MaterialTheme.colorScheme.primary, Modifier.weight(1f))
                    MetricCard("拦截提醒", "${today.blockedAttempts} 次", MaterialTheme.colorScheme.secondary, Modifier.weight(1f))
                }
                Text(
                    "同一次打开只记录 1 次，离开后再次进入才会重新计数。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
        item { Text("近 7 天", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
        item {
            WarmCard {
                val peak = recentDays.maxOf { it.focusMillis }.coerceAtLeast(1L)
                Text("共专注 ${durationLabel(recentDays.sumOf { it.focusMillis })} · ${recentDays.count { it.focusMillis > 0 }} 天有记录",
                    color = MaterialTheme.colorScheme.secondary, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                recentDays.forEachIndexed { index, day ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(if (index == 0) "今天" else day.date.takeLast(5), style = MaterialTheme.typography.labelLarge)
                        LinearProgressIndicator(
                            progress = { day.focusMillis.toFloat() / peak },
                            color = if (index == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.weight(1f).height(7.dp),
                        )
                        Text(durationLabel(day.focusMillis), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        item { Text("应用用时", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
        if (today.appUsageMillis.isEmpty()) {
            item { WarmCard { Text("今天还没有产生记录。") } }
        }
        items(today.appUsageMillis.toList().sortedByDescending { it.second }) { (packageName, millis) ->
            val label = rules.firstOrNull { it.packageName == packageName }?.appLabel ?: packageName
            WarmCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppInitial(label)
                    Spacer(Modifier.size(12.dp))
                    Text(label, Modifier.weight(1f), fontWeight = FontWeight.Medium)
                    Text(usageLabel(millis), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

private sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data object Current : UpdateUiState
    data class Available(val release: ReleaseInfo) : UpdateUiState
    data class Downloading(val release: ReleaseInfo) : UpdateUiState
    data class Ready(val release: ReleaseInfo, val apk: java.io.File) : UpdateUiState
    data class Error(val message: String) : UpdateUiState
}

@Composable
private fun GuardSettings(access: GuardAccess, health: GuardHealth, hasRules: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var alerts by remember { mutableStateOf(GuardNotifications.alertsEnabled(context)) }
    var exact by remember { mutableStateOf(GuardDeadline.canUseAlarm(context)) }
    var showTimer by remember { mutableStateOf(GuardAccess.showTimer(context)) }
    var restricted by remember { mutableStateOf(false) }
    val notice = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        alerts = GuardNotifications.alertsEnabled(context)
    }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, health.connected) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            alerts = GuardNotifications.alertsEnabled(context)
            exact = GuardDeadline.canUseAlarm(context)
            restricted = context.getSystemService(android.app.ActivityManager::class.java).isBackgroundRestricted
        }
    }
    val status = when {
        !access.granted -> "还需要授权"
        !health.connected -> "守护已停止"
        !health.ready -> "正在读取限制清单"
        !hasRules -> "守护待命 · 暂无启用的规则"
        restricted -> "系统限制了后台运行"
        health.longestGapMillis >= 10_000L -> "守护运行中 · 检测到后台延迟"
        !health.observing -> "正在等待系统使用记录"
        health.lastEventMillis == 0L -> "已开始检查 · 等待应用切换"
        else -> "守护运行中"
    }
    WarmCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(if (health.observing && access.granted && !restricted && health.longestGapMillis < 10_000L) Icons.Rounded.CheckCircle else WarmIcons.Shield,
                contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
            Column(Modifier.weight(1f)) {
                Text("应用守护", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
            }
        }
        Text("解锁后识别应用切换。到点提醒，确认后返回桌面。无需无障碍权限。",
            style = MaterialTheme.typography.bodyMedium)
        HorizontalDivider()
        GuardPermission("查看使用情况", "识别正在使用的应用，只统计限制清单", access.usage,
            Settings.ACTION_USAGE_ACCESS_SETTINGS)
        GuardPermission("显示悬浮窗", "在其他应用上层显示你的提醒", access.overlay,
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("到点通知", fontWeight = FontWeight.Medium)
                Text("可选，开启后到点也会发送通知", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = {
                launchSafely(context, "打开通知设置") {
                    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }
            }) { Text(if (alerts) "已允许" else "去开启",
                color = if (alerts) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary) }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            GuardPermission("闹钟和提醒", "可选，让系统在到点时提醒暖刻复查", exact,
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
        }
        health.issue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (health.connected) {
            if (hasRules && access.granted) {
                HorizontalDivider()
                Text(health.lastVisitMillis?.let { "最近一次连续使用 · ${usageLabel(it)}" }
                    ?: "还没识别到受限应用", fontWeight = FontWeight.Medium)
                health.lastReminder?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (health.timerProblem) {
                    Text("悬浮计时未能显示，请检查悬浮窗设置。", color = MaterialTheme.colorScheme.error)
                }
                if (restricted || health.longestGapMillis > 5_000L) {
                    val reason = if (restricted) "系统限制了后台运行。" else
                        "两次检查最长间隔 ${usageLabel(health.longestGapMillis)}。"
                    Text(reason + "请为「${context.getString(R.string.app_name)}」允许后台运行后重新自测。",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                Text(health.testResult ?: "点自测后打开受限应用，观察右上角的 10 秒倒计时。自测不会开启冷静期。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Button(
                    onClick = {
                        launchSafely(context, "守护自测") {
                            val action = if (health.testing) UsageGuardService.ACTION_CANCEL_TEST else UsageGuardService.ACTION_TEST
                            context.startService(Intent(context, UsageGuardService::class.java).setAction(action))
                        }
                    },
                    enabled = health.ready,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (health.testing) "取消自测" else "10 秒自测") }
            }
            OutlinedButton(onClick = { stopGuard(context) }, modifier = Modifier.fillMaxWidth()) {
                Text("停止守护")
            }
        } else {
            Button(
                enabled = access.granted,
                onClick = {
                    startGuard(context)
                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                            context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        notice.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("启动守护") }
        }
    }
    WarmCard {
        Text("后台计时", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("悬浮倒计时", fontWeight = FontWeight.Medium)
                Text("使用受限应用时显示剩余时间。10 秒自测期间会自动显示。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = showTimer, onCheckedChange = {
                GuardAccess.setShowTimer(context, it)
                showTimer = it
            })
        }
        Text("vivo 手机可在系统设置中搜索「后台耗电管理」，找到「${context.getString(R.string.app_name)}」，选择「允许后台高耗电」。这可能增加电量消耗。",
            style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = {
            launchSafely(context, "打开电池设置") {
                try {
                    context.startActivity(Intent(Intent.ACTION_POWER_USAGE_SUMMARY))
                } catch (_: RuntimeException) {
                    context.startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }, modifier = Modifier.fillMaxWidth()) { Text("打开系统电池设置") }
        (health.lastDelivery ?: health.lastAlarm)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (health.longestGapMillis > 5_000L) {
            Text("最长检查间隔 ${usageLabel(health.longestGapMillis)} · 最慢读取 ${health.longestReadMillis} 毫秒",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GuardPermission(title: String, detail: String, granted: Boolean, action: String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = {
            launchSafely(context, title) {
                val pkg = "package:${context.packageName}".toUri()
                try {
                    context.startActivity(Intent(action, pkg))
                } catch (_: RuntimeException) {
                    try { context.startActivity(Intent(action)) }
                    catch (_: RuntimeException) {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
                    }
                }
            }
        }) { Text(if (granted) "已允许" else "去开启",
            color = if (granted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary) }
    }
}

private fun stopGuard(context: Context) {
    launchSafely(context, "停止守护") {
        GuardAccess.remember(context, false)
        val guard = Intent(context, UsageGuardService::class.java)
        context.stopService(guard)
    }
}

private fun startGuard(context: Context) {
    launchSafely(context, "启动守护") {
        check(GuardAccess.read(context).granted)
        GuardAccess.remember(context, true)
        try {
            ContextCompat.startForegroundService(context, Intent(context, UsageGuardService::class.java))
        } catch (error: RuntimeException) {
            GuardAccess.remember(context, false)
            throw error
        }
    }
}

@Composable
private fun SettingsScreen(padding: PaddingValues, access: GuardAccess, health: GuardHealth, hasRules: Boolean,
    requested: ReleaseInfo?, consumed: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val updater = remember { ManualUpdater(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var updateState by remember { mutableStateOf<UpdateUiState>(UpdateUiState.Idle) }
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    fun download(release: ReleaseInfo) {
        updateState = UpdateUiState.Downloading(release)
        scope.launch {
            updateState = when (val result = updater.downloadAndVerify(release)) {
                is DownloadResult.Ready -> UpdateUiState.Ready(release, result.apk)
                is DownloadResult.Error -> UpdateUiState.Error(result.message)
            }
        }
    }
    LaunchedEffect(Unit) {
        requested?.let {
            consumed()
            download(it)
            list.scrollToItem(4)
        }
    }
    fun checkForUpdates() {
        if (updateState == UpdateUiState.Checking) return
        updateState = UpdateUiState.Checking
        scope.launch {
            updateState = when (val result = updater.checkLatest()) {
                UpdateCheckResult.UpToDate -> UpdateUiState.Current
                is UpdateCheckResult.Available -> UpdateUiState.Available(result.release)
                is UpdateCheckResult.Error -> UpdateUiState.Error(result.message)
            }
        }
    }

    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Text("权限与隐私", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(if (BuildConfig.BUILD_TYPE == "preview") "请给「暖刻体验版」授权，原版无需改动。"
                else "查看应用守护状态，或手动检查更新。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                GuardSettings(access, health, hasRules)
            }
        }
        item {
            WarmCard {
                Text("运行与诊断", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("若 vivo 清理了后台，请检查暖刻的自启动和后台耗电设置。系统可能延迟上报，部分页面会阻止悬浮窗。", style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = {
                    launchSafely(context, "打开应用设置") {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
                    }
                }) { Text("打开暖刻系统应用设置") }
                OutlinedButton(onClick = {
                    launchSafely(context, "复制本机诊断") {
                        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                            ClipData.newPlainText("暖刻守护诊断", ServiceDiagnostics.report(context)),
                        )
                        Toast.makeText(context, "诊断已复制；不会自动上传", Toast.LENGTH_SHORT).show()
                    }
                }, modifier = Modifier.fillMaxWidth()) { Text("复制本机诊断") }
                Text("含版本、权限、运行状态、最近读取和切换时间及异常位置。不会复制应用清单、聊天或随记。", style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            WarmCard {
                Text("隐私说明", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("应用守护不读取其他应用的聊天、文字、图片或控件内容。随记只保存你主动填写的内容和选取的照片，并在本机加密；不上传日记、账号或设备标识。学习和使用记录仅保存在本机。")
                Text("点“停止守护”即可停止读取使用情况和拦截，也可在系统设置中撤回授权。", color = MaterialTheme.colorScheme.secondary)
            }
        }
        if (BuildConfig.BUILD_TYPE == "preview") {
            item {
                WarmCard {
                    Text("独立体验版", fontWeight = FontWeight.Bold)
                    Text("此版本不联网更新。原版的随记、规则和统计保留在原应用里。卸载体验版前，请先备份在这里新写的随记。")
                }
            }
        } else item {
            WarmCard {
                Text("更新", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("打开正式版时自动检查 GitHub 新版本。没有后台轮询，下载和安装均由你确认。")
                Text("当前版本 ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                when (val state = updateState) {
                    UpdateUiState.Idle -> Button(
                        onClick = ::checkForUpdates,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Icon(Icons.Rounded.Refresh, null); Spacer(Modifier.size(8.dp)); Text("检查更新") }
                    UpdateUiState.Checking -> Text("正在连接 GitHub…", color = MaterialTheme.colorScheme.secondary)
                    UpdateUiState.Current -> {
                        Text("已经是最新版本。", color = MaterialTheme.colorScheme.secondary, fontWeight = FontWeight.Bold)
                        TextButton(onClick = ::checkForUpdates) { Text("再次检查") }
                    }
                    is UpdateUiState.Available -> ReleaseCard(state.release) { download(state.release) }
                    is UpdateUiState.Downloading -> Text("正在下载并校验 ${state.release.version}…", color = MaterialTheme.colorScheme.secondary)
                    is UpdateUiState.Ready -> {
                        Text("校验通过，可以交给 Android 安装。", color = MaterialTheme.colorScheme.secondary, fontWeight = FontWeight.Bold)
                        Button(onClick = { launchSafely(context, "打开安装页面") { context.startActivity(updater.installIntent(state.apk)) } }, modifier = Modifier.fillMaxWidth()) {
                            Text("打开系统安装确认")
                        }
                    }
                    is UpdateUiState.Error -> {
                        Text(state.message, color = MaterialTheme.colorScheme.error)
                        Button(onClick = ::checkForUpdates, modifier = Modifier.fillMaxWidth()) { Text("重新检查") }
                        TextButton(onClick = {
                            launchSafely(context, "打开发布页") {
                                context.startActivity(Intent(Intent.ACTION_VIEW, ReleaseMetadata.page.toUri()))
                            }
                        }) { Text("打开 GitHub 发布页") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseCard(release: ReleaseInfo, onDownload: () -> Unit) {
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Text("发现 ${release.version}", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    Text(release.title)
    if (release.notes.isNotBlank()) {
        Text(release.notes, maxLines = 6, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(8.dp))
    Button(onClick = onDownload, modifier = Modifier.fillMaxWidth()) { Text("下载更新") }
}

@Composable
private fun RuleEditorDialog(initial: AppRule, onDismiss: () -> Unit, onSave: (AppRule) -> Unit) {
    var session by remember(initial) { mutableStateOf(initial.sessionLimitMinutes.toString()) }
    var daily by remember(initial) { mutableStateOf(initial.dailyLimitMinutes.toString()) }
    var cooldown by remember(initial) { mutableStateOf(initial.cooldownMinutes.toString()) }
    var reminder by remember(initial) { mutableStateOf(initial.reminder) }
    val single = session.toIntOrNull() ?: -1
    val quota = daily.toIntOrNull() ?: -1
    val valid = single >= 0 && quota >= 0 && single + quota > 0 &&
        (single == 0 || (cooldown.toIntOrNull() ?: 0) > 0)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(initial.appLabel) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("填 0 可关闭其中一项上限，至少保留一项。", style = MaterialTheme.typography.bodySmall)
                NumberInput(session, { session = it }, "连续使用上限（分钟）")
                NumberInput(daily, { daily = it }, "每日累计上限（分钟）")
                if (single > 0) NumberInput(cooldown, { cooldown = it }, "单次用完后休息（分钟）")
                OutlinedTextField(
                    value = reminder,
                    onValueChange = { reminder = it.take(100) },
                    label = { Text("提醒内容") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid && reminder.isNotBlank(),
                onClick = {
                    onSave(
                        initial.copy(
                            sessionLimitMinutes = session.toInt(),
                            dailyLimitMinutes = daily.toInt(),
                            cooldownMinutes = cooldown.toIntOrNull()?.coerceAtLeast(1) ?: initial.cooldownMinutes,
                            reminder = reminder.trim(),
                        ),
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun NumberInput(value: String, onValueChange: (String) -> Unit, label: String) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValueChange(it.filter(Char::isDigit).take(3)) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

private data class InstalledApp(val packageName: String, val label: String)

@Composable
private fun AppPickerDialog(excluded: Set<String>, onDismiss: () -> Unit, onChoose: (InstalledApp) -> Unit) {
    var query by remember { mutableStateOf("") }
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        failed = false
        try {
            apps = withContext(Dispatchers.IO) { loadLaunchableApps(context) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            failed = true
        }
    }
    val filtered = remember(apps, query, excluded) {
        apps.orEmpty().filter { it.packageName !in excluded && (it.label.contains(query, true) || it.packageName.contains(query, true)) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择要限制的应用") },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                when {
                    failed -> TextButton(onClick = { attempt++ }) { Text("读取应用失败，点击重试") }
                    apps == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    filtered.isEmpty() -> Text(if (query.isBlank()) "没有可添加的应用" else "没有匹配的应用")
                }
                LazyColumn(Modifier.height(360.dp)) {
                    items(filtered, key = InstalledApp::packageName) { app ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { onChoose(app) }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppInitial(app.label)
                            Spacer(Modifier.size(12.dp))
                            Column {
                                Text(app.label, fontWeight = FontWeight.Medium)
                                Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun AppInitial(label: String) {
    Box(
        Modifier.size(42.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(label.take(1).ifBlank { "·" }, color = MaterialTheme.colorScheme.onSecondaryContainer, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun MetricCard(title: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(Modifier.padding(horizontal = 15.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                value,
                color = accent,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun WarmCard(
    container: Color = MaterialTheme.colorScheme.surface,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
            content = content,
        )
    }
}

@Suppress("DEPRECATION")
private fun loadLaunchableApps(context: Context): List<InstalledApp> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val safe = safetyPackages(context)
    return context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        .asSequence()
        .filter { it.activityInfo.packageName !in safe }
        .map {
            val pkg = it.activityInfo.packageName
            InstalledApp(pkg, runCatching { it.loadLabel(context.packageManager).toString() }.getOrDefault(pkg))
        }
        .distinctBy(InstalledApp::packageName)
        .sortedBy(InstalledApp::label)
        .toList()
}

private inline fun launchSafely(context: Context, operation: String, block: () -> Unit) {
    try { block() } catch (error: RuntimeException) {
        ServiceDiagnostics.error(context, operation, error)
        Toast.makeText(context, "$operation 失败，请查看本机诊断", Toast.LENGTH_LONG).show()
    }
}

private fun durationLabel(millis: Long): String = when {
    millis in 1L..59_999L -> "不足 1 分钟"
    else -> "${millis / 60_000} 分钟"
}

private fun formatDuration(millis: Long): String {
    val minutes = TimeUnit.MILLISECONDS.toMinutes(millis + 999L)
    val seconds = TimeUnit.MILLISECONDS.toSeconds(millis + 999L) % 60
    return "%02d:%02d".format(minutes, seconds)
}
