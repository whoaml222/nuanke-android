package com.nuanke.focus.diary

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.flow.filterNotNull
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import com.nuanke.focus.ui.WarmIcons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuanke.focus.data.AppStore
import com.nuanke.focus.data.DayStats
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DiaryRoot(activity: DiaryActivity, repository: DiaryRepository, store: AppStore) {
    val unlocked = activity.unlocked
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    fun finishEntry() {
        val id = activity.editorId ?: return
        if (closing) return
        closing = true
        scope.launch {
            try {
                if (repository.saveNow() && activity.unlocked && activity.editorId == id) activity.editorId = null
            } finally { closing = false }
        }
    }
    BackHandler(unlocked && activity.editorId != null) { finishEntry() }
    Scaffold(
        topBar = { TopAppBar(
            title = { Text(if (activity.editorId == null || !unlocked) "随记" else "留给自己的一页") },
            navigationIcon = { IconButton(onClick = {
                if (unlocked && activity.editorId != null) finishEntry() else activity.leave("TODAY")
            }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") } },
            actions = {
                if (unlocked && activity.editorId != null) TextButton(onClick = ::finishEntry, enabled = !closing) { Text(if (closing) "保存中" else "完成") }
                if (unlocked) IconButton(onClick = activity::lock) { Icon(Icons.Rounded.Lock, "锁定随记") }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        ) },
        bottomBar = { if (activity.editorId == null || !unlocked) DiaryNavigation(activity) },
    ) { padding ->
        if (!unlocked) {
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(28.dp), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.Lock, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(24.dp))
                Text("这里，安心记录自己", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(12.dp))
                Text("验证后才能查看文字和照片。离开随记或切到后台后，会重新锁定。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(24.dp))
                Button(onClick = activity::authenticate, enabled = !activity.authBusy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (activity.authBusy) "等待系统验证…" else "验证并打开")
                }
                TextButton(onClick = activity::openSecuritySettings) { Text("设置手机锁屏密码") }
                if (activity.authMessage.isNotBlank()) Text(activity.authMessage, color = MaterialTheme.colorScheme.error)
            }
        } else {
            DiaryUnlocked(activity, repository, store, Modifier.padding(padding), closing)
        }
    }
}

@Composable
private fun DiaryNavigation(activity: DiaryActivity) {
    NavigationBar {
        listOf(Triple("TODAY", "今天", Icons.Rounded.Home), Triple("RULES", "限制", WarmIcons.Shield),
            Triple("DIARY", "随记", WarmIcons.Diary), Triple("STATS", "回顾", WarmIcons.Chart)).forEach { (key, title, icon) ->
            NavigationBarItem(selected = key == "DIARY", onClick = { if (key != "DIARY") activity.leave(key) },
                icon = { Icon(icon, null) }, label = { Text(title) })
        }
    }
}

@Composable
private fun DiaryUnlocked(activity: DiaryActivity, repository: DiaryRepository, store: AppStore, modifier: Modifier, closing: Boolean) {
    val entries by repository.entries.collectAsStateWithLifecycle()
    val saveStatus by repository.status.collectAsStateWithLifecycle()
    val today by store.todayStats.collectAsStateWithLifecycle(initialValue = DayStats(LocalDate.now().toString()))
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(false) }
    var loadFailure by remember { mutableStateOf(false) }
    var loadAttempt by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var trash by remember { mutableStateOf(false) }
    val filters = remember(trash) { DiaryFilters() }
    var tools by remember { mutableStateOf(false) }
    val app = activity.application as com.nuanke.focus.NuankeApplication
    var backupStatus by remember { mutableStateOf(DailyBackup.status(app)) }
    fun backupAction(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
                message = DailyBackup.status(app)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { message = "操作未完成，请检查文件夹授权、剩余空间和 64 MB 上限。" }
            finally { busy = false; backupStatus = DailyBackup.status(app) }
        }
    }
    var deleteId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(loadAttempt) {
        loadFailure = false
        try { repository.load(); loaded = true } catch (_: Exception) { loadFailure = true }
    }
    LaunchedEffect(activity, loaded) {
        if (!loaded) return@LaunchedEffect
        // Consuming the request must not cancel the coroutine that reports its outcome.
        snapshotFlow { activity.photoRequest }.filterNotNull().collect { request ->
            activity.photoRequest = null
            busy = true
            try {
                val count = withContext(kotlinx.coroutines.NonCancellable) { repository.addPhotos(request.first, request.second) }
                message = "已加入 $count 张照片，每篇最多 6 张。"
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { message = "照片未导入，请检查图片是否可读及手机剩余空间，再重试。" }
            finally { busy = false }
        }
    }
    if (!loaded) {
        Column(modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
            if (loadFailure) {
                Text("暂时无法打开本机日记。原数据未被清除，请勿卸载或清除应用数据。")
                TextButton(onClick = { loadAttempt++ }) { Text("重试") }
            } else { CircularProgressIndicator(); Text("正在打开本机日记…") }
        }
        return
    }
    val current = entries.firstOrNull { it.id == activity.editorId }
    Column(modifier.fillMaxSize()) {
        if (activity.authMessage.isNotBlank()) {
            Text(activity.authMessage, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error)
        }
        if (saveStatus.startsWith("保存失败")) {
            TextButton(onClick = repository::retrySave, modifier = Modifier.fillMaxWidth()) {
                Text(saveStatus, color = MaterialTheme.colorScheme.error)
            }
        }
        if (message.isNotBlank()) {
            TextButton(onClick = { message = "" }, modifier = Modifier.fillMaxWidth()) { Text(message) }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (current != null) {
            key(current.id) {
                DiaryEditor(current, today, repository, saveStatus, busy || closing,
                    onPhotos = { activity.choosePhotos(current.id) },
                    onTrash = { repository.edit(current.id) { it.copy(deletedAt = System.currentTimeMillis()) }; activity.editorId = null })
            }
        } else {
            DiaryList(entries, trash, filters, backupStatus, onTrash = { trash = !trash }, onTools = {
                if (!busy) { backupStatus = DailyBackup.status(app); tools = true }
            },
                onCreate = { runCatching { activity.editorId = repository.create() }.onFailure { message = "暂时无法新建，请检查空间或先备份。" } },
                onOpen = { activity.editorId = it.id },
                onRestore = { entry -> repository.edit(entry.id) { it.copy(deletedAt = null) } },
                onDelete = { deleteId = it.id })
        }
    }
    if (deleteId != null) AlertDialog(
        onDismissRequest = { deleteId = null }, title = { Text("永久删除这篇随记？") },
        text = { Text("文字和日记内的照片副本将无法恢复；相册原图不受影响。") },
        confirmButton = { TextButton(onClick = {
            val id = deleteId ?: return@TextButton
            deleteId = null
            scope.launch {
                try { repository.permanentlyDelete(id) }
                catch (_: Exception) { message = "删除未完成，请重试。" }
            }
        }) { Text("永久删除") } }, dismissButton = { TextButton(onClick = { deleteId = null }) { Text("保留") } },
    )
    if (tools) AlertDialog(onDismissRequest = { tools = false }, title = { Text("备份与隐私") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val enabled = DailyBackup.enabled(app)
            Text(backupStatus, color = MaterialTheme.colorScheme.secondary, fontWeight = FontWeight.Bold)
            Text("选一个手机本地文件夹，立即备份一次。之后每天自动保存，成功后清理 30 天前的自动副本。系统可能延后执行。", style = MaterialTheme.typography.bodyMedium)
            if (enabled) Button(onClick = { tools = false; backupAction { DailyBackup.runDue(app, true) } },
                modifier = Modifier.fillMaxWidth()) { Text("立即备份") }
            FilledTonalButton(onClick = { tools = false; activity.chooseFolder() }, modifier = Modifier.fillMaxWidth()) {
                Text(if (enabled) "更换文件夹或密码" else "开启每日备份")
            }
            if (enabled) TextButton(onClick = { tools = false; backupAction { DailyBackup.disable(app) } }) {
                Text("关闭自动备份，保留已有文件")
            }
            HorizontalDivider()
            Text("手动备份与迁移", fontWeight = FontWeight.Bold)
            Text("含文字、照片与回收站，单份上限 64 MB。恢复仅添加缺少的随记。选云盘会由该服务保存文件。卸载前请先备份。", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { tools = false; activity.chooseBackup(true) }, modifier = Modifier.fillMaxWidth()) { Text("创建加密备份") }
            OutlinedButton(onClick = { tools = false; activity.chooseBackup(false) }, modifier = Modifier.fillMaxWidth()) { Text("恢复加密备份") }
        }
    }, confirmButton = { TextButton(onClick = { tools = false }) { Text("知道了") } })
    activity.folderRequest?.let { folder ->
        BackupPasswordDialog(true, busy, "", onDismiss = { if (!busy) activity.folderRequest = null },
            automatic = true, onSubmit = { password ->
                activity.folderRequest = null
                backupAction { DailyBackup.configure(app, folder, password) }
            })
    }
    val document = activity.documentRequest
    var backupError by remember(document) { mutableStateOf("") }
    if (document != null) BackupPasswordDialog(document.first, busy, backupError,
        onDismiss = { if (!busy) activity.documentRequest = null },
        onSubmit = { password ->
            backupError = ""
            busy = true
            scope.launch {
                try {
                    if (document.first) { repository.export(document.second, password); message = "加密备份已保存，请妥善保管密码。" }
                    else { val count = repository.restore(document.second, password); message = "已恢复 $count 篇随记，已有内容未被覆盖。" }
                    activity.documentRequest = null
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) {
                    backupError = if (document.first) "备份未完成，请检查剩余空间和 64 MB 大小限制。未完成文件不可用于恢复。"
                    else "恢复失败，请检查密码、文件和剩余空间。原日记未被覆盖。"
                }
                finally { password.fill('\u0000'); busy = false }
            }
        })
}

private class DiaryFilters {
    val query = mutableStateOf("")
    val month = mutableStateOf(YearMonth.now())
    val day = mutableStateOf<LocalDate?>(null)
}

@Composable
private fun DiaryList(entries: List<DiaryEntry>, trash: Boolean, filters: DiaryFilters, backupStatus: String, onTrash: () -> Unit, onTools: () -> Unit,
    onCreate: () -> Unit, onOpen: (DiaryEntry) -> Unit, onRestore: (DiaryEntry) -> Unit, onDelete: (DiaryEntry) -> Unit) {
    var query by filters.query
    var month by filters.month
    var day by filters.day
    var pickDate by remember { mutableStateOf(false) }
    val context = LocalContext.current
    if (pickDate) DisposableEffect(context) {
        val selected = day ?: month.atDay(1)
        val dialog = DatePickerDialog(context, { _, year, m, d ->
            val chosen = LocalDate.of(year, m + 1, d)
            day = chosen
            month = YearMonth.from(chosen)
        }, selected.year, selected.monthValue - 1, selected.dayOfMonth)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { pickDate = false }
        dialog.show()
        onDispose { dialog.setOnDismissListener(null); dialog.dismiss() }
    }
    val visible = remember(entries, trash, query, month, day) {
        entries.filter { (it.deletedAt != null) == trash && it.matches(query) &&
            (trash || query.isNotBlank() || (day?.toString()?.let { chosen -> it.date == chosen } ?: it.date.startsWith(month.toString()))) }
            .sortedWith(DiaryEntry.NEWEST_FIRST)
    }
    val grouped = remember(visible) { visible.groupBy { it.date } }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (trash) Icons.Rounded.Delete else WarmIcons.Diary, null, tint = MaterialTheme.colorScheme.secondary)
                            Spacer(Modifier.width(10.dp))
                            Text(if (trash) "暂时收起的片段" else "把这一刻留给自己", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                        if (trash) Text("删除 30 天后，下次打开随记时自动清理。")
                        else {
                            Text("共 ${entries.count { it.deletedAt == null }} 篇随记  ·  本机加密", style = MaterialTheme.typography.bodyMedium)
                            Surface(onClick = onTools, shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f)) {
                                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Rounded.Lock, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.secondary)
                                    Spacer(Modifier.width(8.dp))
                                    Text(backupStatus, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                    Text("备份", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (trash) "回收站" else "我的随记", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onTrash) { Text(if (trash) "返回随记" else "回收站") }
                    IconButton(onClick = onTools) { Icon(Icons.Rounded.MoreVert, "备份与隐私") }
                }
            }
            item {
                OutlinedTextField(query, { query = it.take(100) }, Modifier.fillMaxWidth(), singleLine = true,
                    shape = RoundedCornerShape(20.dp), placeholder = { Text("搜索文字、心情或标签") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "清空搜索") } })
            }
            item {
                if (query.isBlank() && !trash) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        IconButton(onClick = { month = month.minusMonths(1); day = null }) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "上个月") }
                        TextButton(onClick = { pickDate = true }) { Text(day?.toString() ?: "${month.year} 年 ${month.monthValue} 月") }
                        IconButton(onClick = { month = month.plusMonths(1); day = null }) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "下个月") }
                    }
                    if (day != null) TextButton(onClick = { day = null }) { Text("显示整月") }
                }
                Text(if (trash || query.isNotBlank()) "全部日期 · 找到 ${visible.size} 篇" else "${visible.size} 篇片段 · 按记录时间排列",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (visible.isEmpty()) item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(if (query.isNotBlank()) "没有找到这段文字" else if (trash) "这里暂时没有日记" else "这一页，还等着你的故事")
                        Text(if (query.isNotBlank()) "换个关键词试试，或清空搜索。" else if (trash) "收起的随记会在这里保留 30 天。" else "轻点右下角「写一篇」，记下此刻。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            grouped.forEach { (date, dayEntries) ->
                item(key = "date:$date") {
                    Text(LocalDate.parse(date).format(DateTimeFormatter.ofPattern("yyyy 年 M 月 d 日 · EEEE", Locale.SIMPLIFIED_CHINESE)),
                        Modifier.padding(top = 10.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(dayEntries, key = { it.id }) { entry ->
                    Card(onClick = { onOpen(entry) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                                    Text(entry.recordedTime, Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer)
                                }
                                if (entry.mood.isNotBlank()) Text(entry.mood, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.secondary)
                            }
                            Text(entry.title.ifBlank { if (entry.isEmpty) "待续的一页" else "无题，也很好" },
                                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (entry.body.isNotBlank()) Text(entry.body, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (entry.photos.isNotEmpty() || entry.tags.isNotBlank()) Text(
                                listOfNotNull(if (entry.photos.isNotEmpty()) "${entry.photos.size} 张照片" else null,
                                    entry.tags.takeIf { it.isNotBlank() }).joinToString("  ·  "),
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (trash) Row {
                                TextButton(onClick = { onRestore(entry) }) { Text("恢复") }
                                TextButton(onClick = { onDelete(entry) }) { Text("永久删除") }
                            }
                        }
                    }
                }
            }
        }
        if (!trash) ExtendedFloatingActionButton(onClick = onCreate, modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
            icon = { Icon(WarmIcons.Diary, null) }, text = { Text("写一篇") },
            containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiaryEditor(entry: DiaryEntry, today: DayStats, repository: DiaryRepository, saveStatus: String, busy: Boolean,
    onPhotos: () -> Unit, onTrash: () -> Unit) {
    val readOnly = entry.deletedAt != null || busy
    var options by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf<String?>(null) }
    var expandedPhoto by remember { mutableStateOf<String?>(null) }
    var confirmTrash by remember { mutableStateOf(false) }
    var momentPicker by remember { mutableStateOf<String?>(null) }
    fun edit(transform: (DiaryEntry) -> DiaryEntry) { repository.edit(entry.id, transform) }
    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("记录时间", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.secondary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AssistChip(enabled = !readOnly, onClick = { momentPicker = "date" }, label = { Text(entry.date) },
                            leadingIcon = { Icon(Icons.Rounded.DateRange, null, Modifier.size(18.dp)) })
                        AssistChip(enabled = !readOnly, onClick = { momentPicker = "time" },
                            label = { Text(entry.recordedTime, fontWeight = FontWeight.SemiBold) },
                            leadingIcon = { Icon(WarmIcons.Clock, null, Modifier.size(18.dp)) })
                    }
                    Text("轻点可修改 · 24 小时制，编辑正文不会改变时间", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(if (saveStatus.startsWith("已保存")) Icons.Rounded.CheckCircle else Icons.Rounded.Info, null,
                    Modifier.size(16.dp), tint = MaterialTheme.colorScheme.secondary)
                Text(saveStatus, style = MaterialTheme.typography.labelSmall,
                    color = if (saveStatus.startsWith("保存失败")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (entry.deletedAt != null) item { Text("这篇在回收站中。返回列表恢复后，可以继续编辑。") }
        item {
            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.padding(6.dp)) {
                    val fieldColors = TextFieldDefaults.colors(
                        focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                        unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                        disabledContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                        focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                        unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                        disabledIndicatorColor = androidx.compose.ui.graphics.Color.Transparent)
                    TextField(entry.title, { value -> edit { it.copy(title = value.take(120)) } }, Modifier.fillMaxWidth(),
                        placeholder = { Text("给这一页起个名字（选填）", style = MaterialTheme.typography.titleMedium) },
                        textStyle = MaterialTheme.typography.titleLarge, readOnly = readOnly, singleLine = true, colors = fieldColors)
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    TextField(entry.body, { value -> edit { it.copy(body = value.take(100_000)) } },
                        Modifier.fillMaxWidth().heightIn(min = 230.dp), maxLines = 16, readOnly = readOnly, colors = fieldColors,
                        placeholder = { Text("今天，有什么想留给自己？\n\n开心、疲惫，或只是平淡的一天，都可以写在这里。") })
                }
            }
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = onPhotos, enabled = !readOnly && entry.photos.size < DiaryEntry.MAX_PHOTOS,
                    label = { Text("照片 ${entry.photos.size}/6") }, leadingIcon = { Icon(WarmIcons.Photo, null, Modifier.size(18.dp)) })
                AssistChip(onClick = { options = !options }, enabled = !readOnly,
                    label = { Text(if (options) "收起心情与标签" else "心情与标签") })
                AssistChip(onClick = { prompt = listOf("今天有什么小事让你开心？", "有什么想对现在的自己说？", "今天最想记住的是哪一个瞬间？").random() },
                    enabled = !readOnly, label = { Text("一点灵感") })
            }
        }
        if (prompt != null) item { Text(prompt!!, color = MaterialTheme.colorScheme.secondary) }
        if (options) item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("开心", "平静", "疲惫", "低落", "期待").forEach { mood ->
                        FilterChip(selected = entry.mood == mood, onClick = { edit { it.copy(mood = if (it.mood == mood) "" else mood) } },
                            enabled = !readOnly, label = { Text(mood) })
                    }
                }
                OutlinedTextField(entry.tags, { value -> edit { it.copy(tags = value.take(120)) } }, Modifier.fillMaxWidth(),
                    enabled = !readOnly, singleLine = true, label = { Text("标签（选填，如：生活 学习）") })
            }
        }
        items(entry.photos, key = { it }) { id ->
            Column {
                DiaryPhoto(repository, id, Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(20.dp)).clickable { expandedPhoto = id })
                if (!readOnly) TextButton(onClick = { edit { it.copy(photos = it.photos - id) } }) { Text("移除这张照片") }
            }
        }
        if (!readOnly) item {
            Column {
                TextButton(enabled = entry.body.length < 99_900, onClick = {
                    val snapshot = "${today.date} · 专注 ${today.focusMillis / 60_000} 分钟，完成 ${today.focusCompletions} 轮。"
                    edit { it.copy(body = (it.body + if (it.body.isBlank()) snapshot else "\n\n$snapshot").take(100_000)) }
                }) { Icon(WarmIcons.Timer, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("插入今日专注记录") }
                TextButton(onClick = { confirmTrash = true }) { Text("移入回收站") }
            }
        }
    }
    momentPicker?.let { kind ->
        DiaryMomentPicker(entry, kind == "time", onDismiss = { momentPicker = null },
            onDate = { date -> edit { it.copy(date = date) } }, onTime = { time -> edit { it.copy(time = time) } })
    }
    if (confirmTrash) AlertDialog(onDismissRequest = { confirmTrash = false }, title = { Text("暂时收起这一篇？") },
        text = { Text("移入回收站后，30 天内可以恢复。") },
        confirmButton = { TextButton(onClick = { confirmTrash = false; onTrash() }) { Text("移入回收站") } },
        dismissButton = { TextButton(onClick = { confirmTrash = false }) { Text("继续写") } })
    if (expandedPhoto != null) AlertDialog(onDismissRequest = { expandedPhoto = null },
        text = { DiaryPhoto(repository, expandedPhoto!!, Modifier.fillMaxWidth().height(420.dp), ContentScale.Fit) },
        confirmButton = { TextButton(onClick = { expandedPhoto = null }) { Text("关闭") } })
}

/** Dispose native dialogs on lock/navigation so a stale callback cannot edit a hidden diary. */
@Composable
private fun DiaryMomentPicker(entry: DiaryEntry, time: Boolean, onDismiss: () -> Unit,
    onDate: (String) -> Unit, onTime: (String) -> Unit) {
    val context = LocalContext.current
    DisposableEffect(entry.id, time, context) {
        val dialog = if (time) {
            diaryTimePicker(context, entry.recordedTime, onTime)
        } else {
            val date = LocalDate.parse(entry.date)
            DatePickerDialog(context, { _, year, month, day -> onDate(LocalDate.of(year, month + 1, day).toString()) },
                date.year, date.monthValue - 1, date.dayOfMonth)
        }
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { onDismiss() }
        dialog.show()
        onDispose { dialog.setOnDismissListener(null); dialog.dismiss() }
    }
}

internal fun diaryTimePicker(context: android.content.Context, value: String, onTime: (String) -> Unit): TimePickerDialog {
    val current = LocalTime.parse(value)
    return TimePickerDialog(context, { _, hour, minute ->
        onTime(LocalTime.of(hour, minute).format(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)))
    }, current.hour, current.minute, true).apply {
        setTitle("记录时间 · 24 小时制")
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}

@Composable
private fun DiaryPhoto(repository: DiaryRepository, id: String, modifier: Modifier, scale: ContentScale = ContentScale.Crop) {
    var bitmap by remember(id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(id) {
        bitmap = try { repository.image(id) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { null }
    }
    val image = bitmap
    if (image != null) Image(image.asImageBitmap(), "日记照片", modifier, contentScale = scale)
    else Box(modifier, contentAlignment = Alignment.Center) { Text("照片加载中或暂时不可用") }
}

@Composable
private fun BackupPasswordDialog(export: Boolean, busy: Boolean, error: String, onDismiss: () -> Unit, automatic: Boolean = false, onSubmit: (CharArray) -> Unit) {
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (export) "设置备份密码" else "输入备份密码") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (automatic) Text("为每天自动保存，暖刻会用手机密钥加密保管密码。换机或重装后仍需输入此密码，旧文件继续使用原密码。")
            Text(if (export) "使用 8–128 个字符，建议用较长且独立的密码。密码无法找回。" else "请输入创建此备份时设置的密码。恢复不覆盖已有日记。")
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            OutlinedTextField(password, { password = it.take(128) }, label = { Text("备份密码") }, enabled = !busy,
                singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (export) OutlinedTextField(confirmation, { confirmation = it.take(128) }, label = { Text("再输入一次") }, enabled = !busy,
                singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }, confirmButton = { TextButton(enabled = !busy && password.length >= 8 && (!export || password == confirmation), onClick = {
        val chars = password.toCharArray(); password = ""; confirmation = ""; onSubmit(chars)
    }) { Text(if (export) "加密并保存" else "验证并恢复") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } })
}
