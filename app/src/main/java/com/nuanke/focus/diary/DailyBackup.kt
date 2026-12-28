package com.nuanke.focus.diary

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.edit
import androidx.core.net.toUri
import com.nuanke.focus.NuankeApplication
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object DailyBackup {
    private const val JOB = 4201
    private const val FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private fun settings(c: Context) = c.getSharedPreferences("diary_schedule", Context.MODE_PRIVATE)
    fun enabled(c: Context) = settings(c).contains("folder")
    fun status(c: Context): String {
        val p = settings(c)
        if (!enabled(c)) return "自动备份未开启"
        val time = p.getString("last", null) ?: "等待首次备份"
        return if (p.getBoolean("failed", false)) "备份失败 · 上次成功 $time" else "上次备份 $time"
    }

    private fun schedule(c: Context) {
        val scheduler = c.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(JOB) != null) return
        val job = JobInfo.Builder(JOB, ComponentName(c, BackupJob::class.java))
            .setPersisted(true).setPeriodic(12 * 60 * 60_000L).build()
        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS)
    }

    fun catchUp(app: NuankeApplication) {
        scope.launch { runCatching { if (enabled(app)) runDue(app) } }
    }

    suspend fun configure(app: NuankeApplication, folder: Uri, password: CharArray) {
        try {
            withContext(Dispatchers.IO + NonCancellable) {
                lock.withLock {
                    require(password.size in 8..128)
                    val old = settings(app).getString("folder", null)
                    app.contentResolver.takePersistableUriPermission(folder, FLAGS)
                    try {
                        val token = app.diary.sealPassword(password)
                        schedule(app)
                        write(app, folder, token, UUID.randomUUID().toString())
                    } catch (e: Exception) {
                        if (old != folder.toString()) release(app, folder)
                        if (old == null) app.getSystemService(JobScheduler::class.java).cancel(JOB)
                        throw e
                    }
                    if (old != null && old != folder.toString()) release(app, old.toUri())
                }
            }
        } finally { password.fill('\u0000') }
    }

    private fun release(c: Context, folder: Uri) {
        runCatching { c.contentResolver.releasePersistableUriPermission(folder, FLAGS) }
    }

    @Suppress("UseKtx") // Check synchronous commit before releasing the grant.
    suspend fun disable(c: Context) = withContext(Dispatchers.IO + NonCancellable) {
        lock.withLock {
            val folder = settings(c).getString("folder", null)
            check(settings(c).edit().clear().commit())
            c.getSystemService(JobScheduler::class.java).cancel(JOB)
            if (folder != null) release(c, folder.toUri())
        }
    }

    suspend fun runDue(app: NuankeApplication, force: Boolean = false) = withContext(Dispatchers.IO) {
        lock.withLock {
            val p = settings(app)
            val folder = p.getString("folder", null) ?: return@withLock
            try {
                schedule(app)
                if (!force && p.getString("day", null) == LocalDate.now().toString()) return@withLock
                write(app, folder.toUri(), requireNotNull(p.getString("token", null)),
                    requireNotNull(p.getString("owner", null)))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                p.edit { putBoolean("failed", true) }
                throw e
            }
        }
    }

    // Only remove documents recorded after a successful read-back by this installation.
    internal fun expired(day: String, today: LocalDate): Boolean =
        runCatching { LocalDate.parse(day).isBefore(today.minusDays(29)) }.getOrDefault(false)

    private suspend fun write(app: NuankeApplication, folder: Uri, token: String, owner: String) {
        val resolver = app.contentResolver
        val prefs = settings(app)
        val parent = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val today = LocalDate.now()
        val temp = File.createTempFile("scheduled-", ".tmp", app.cacheDir)
        try {
            app.diary.export(Uri.fromFile(temp), app.diary.openPassword(token))
            check(temp.length() in 64L..DiaryCrypto.MAX_BACKUP.toLong())
            val name = "暖刻随记-$today-${UUID.randomUUID().toString().take(8)}.nkdiary"
            val uri = requireNotNull(DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name))
            check(uri.authority == folder.authority && uri != parent)
            val records = prefs.getStringSet("records", emptySet()).orEmpty().toMutableSet()
            check(records.none { it.substringAfterLast('|') == uri.toString() })
            val expected: ByteArray
            try {
                val hash = MessageDigest.getInstance("SHA-256")
                requireNotNull(resolver.openOutputStream(uri, "w")).use { output ->
                    java.security.DigestInputStream(temp.inputStream(), hash).use { it.copyTo(output) }
                }
                expected = hash.digest()
                requireNotNull(resolver.openInputStream(uri)).use { input -> check(matchesBackup(input, expected)) }
            } catch (failure: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                throw failure
            }
            if (prefs.getString("owner", null) != owner) records.clear()
            val last = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            val digest = android.util.Base64.encodeToString(expected, android.util.Base64.NO_WRAP)
            records.add("$today|$digest|$uri")
            check(prefs.edit().putString("folder", folder.toString()).putString("token", token)
                .putString("owner", owner).putString("day", today.toString()).putString("last", last)
                .putBoolean("failed", false).putStringSet("records", records.toSet()).commit())
            records.removeAll { record ->
                val old = record.substringAfterLast('|').toUri()
                old != uri && old.authority == folder.authority && expired(record.substringBefore('|'), today) &&
                    runCatching {
                        // A provider can reuse an old path for a user's replacement file.
                        val saved = record.substringAfter('|').substringBefore('|')
                        val same = requireNotNull(resolver.openInputStream(old)).use {
                            matchesBackup(it, android.util.Base64.decode(saved, android.util.Base64.NO_WRAP))
                        }
                        !same || DocumentsContract.deleteDocument(resolver, old)
                    }.getOrDefault(false)
            }
            prefs.edit { putStringSet("records", records) }
        } finally { temp.delete() }
    }

    internal fun matchesBackup(input: java.io.InputStream, expected: ByteArray): Boolean {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32768)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > DiaryCrypto.MAX_BACKUP) return false
            hash.update(buffer, 0, n)
        }
        return expected.contentEquals(hash.digest())
    }
}

class BackupJob : JobService() {
    private var task: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        task = CoroutineScope(Dispatchers.Main).launch {
            try { DailyBackup.runDue(application as NuankeApplication) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Failure is shown in the unlocked diary. */ }
            if (isActive) jobFinished(params, false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        return false
    }
}
