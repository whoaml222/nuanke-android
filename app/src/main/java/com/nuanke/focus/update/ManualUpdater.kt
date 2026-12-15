package com.nuanke.focus.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.nuanke.focus.BuildConfig
import com.nuanke.focus.domain.UpdatePolicy
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request

data class ReleaseInfo(
    val version: String,
    val title: String,
    val notes: String,
    val apkUrl: String,
    val sha256Url: String,
)

sealed interface UpdateCheckResult {
    data object UpToDate : UpdateCheckResult
    data class Available(val release: ReleaseInfo) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

sealed interface DownloadResult {
    data class Ready(val apk: File) : DownloadResult
    data class Error(val message: String) : DownloadResult
}

class ManualUpdater(private val context: Context) {
    private val client = OkHttpClient.Builder()
        .followRedirects(true).followSslRedirects(false)
        .callTimeout(3, java.util.concurrent.TimeUnit.MINUTES)
        .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            // Validate every redirect before sending its HTTP request, not only the final response.
            requireAllowedUrl(chain.request().url.toString())
            chain.proceed(chain.request())
        }.build()

    /** This is intentionally called only from the explicit Settings-screen button handler. */
    suspend fun checkLatest(): UpdateCheckResult = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = "https://api.github.com/repos/${BuildConfig.UPDATE_REPOSITORY}/releases/latest"
            val body = getText(endpoint, "application/vnd.github+json")
            ReleaseMetadata.parse(body)
        }.getOrElse {
            if (it is CancellationException) throw it
            UpdateCheckResult.Error(ReleaseMetadata.errorMessage(it))
        }
    }

    suspend fun downloadAndVerify(release: ReleaseInfo): DownloadResult = withContext(Dispatchers.IO) {
        var partial: File? = null
        runCatching {
            UpdatePolicy.requireVersion(release.version)
            val updateDir = File(context.filesDir, "updates")
            check(updateDir.isDirectory || updateDir.mkdirs()) { "无法创建更新目录，请检查剩余空间" }
            val cutoff = System.currentTimeMillis() - 24 * 60 * 60_000L
            updateDir.listFiles()?.filter { it.isFile && it.name.startsWith("nuanke-") &&
                it.extension == "apk" && it.lastModified() < cutoff }?.forEach { it.delete() }
            // No remote path components; separate downloads cannot overwrite one another.
            val output = File.createTempFile("nuanke-", ".apk", updateDir).also { partial = it }
            val expected = ReleaseMetadata.checksum(getText(release.sha256Url, "text/plain"), release.version)
            download(release.apkUrl, output)
            currentCoroutineContext().ensureActive()
            val actual = sha256(output)
            if (actual != expected) throw UpdateFailure("安装包校验未通过，已停止更新，请重新下载。")
            val candidate = apkCertificateDigests(output, release.version)
            if (candidate.isEmpty() || candidate != installedCertificateDigests()) {
                throw UpdateFailure("安装包签名与当前暖刻不一致，已停止更新。请保留现有应用。")
            }
            currentCoroutineContext().ensureActive()
            DownloadResult.Ready(output)
        }.getOrElse {
            partial?.delete()
            if (it is CancellationException) throw it
            DownloadResult.Error(ReleaseMetadata.errorMessage(it))
        }
    }

    fun installIntent(apk: File): Intent {
        if (!context.packageManager.canRequestPackageInstalls()) {
            return Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${context.packageName}".toUri(),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    // Runs on IO. Cancelling the Settings screen closes a stalled connection immediately.
    private suspend fun <T> fetch(request: Request, metadata: Boolean, consume: (okhttp3.ResponseBody) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            if (metadata) call.timeout().timeout(20, java.util.concurrent.TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching {
                call.execute().use { response ->
                    if (response.code == 403 || response.code == 429) {
                        throw UpdateFailure("GitHub 暂时限制了请求次数，请稍后再试。")
                    }
                    if (!response.isSuccessful) throw UpdateFailure("GitHub 暂时无法提供更新（${response.code}），请稍后重试。")
                    requireAllowedUrl(response.request.url.toString())
                    consume(checkNotNull(response.body))
                }
            })
        }

    private suspend fun getText(url: String, accept: String): String {
        requireAllowedUrl(url)
        val request = Request.Builder()
            .url(url)
            .header("Accept", accept)
            .header("User-Agent", "Nuanke/${BuildConfig.VERSION_NAME}")
            .build()
        return fetch(request, metadata = true) { body ->
            body.byteStream().use { input ->
                val bytes = input.readBytesLimited(4 * 1024 * 1024)
                bytes.toString(Charsets.UTF_8)
            }
        }
    }

    private suspend fun download(url: String, output: File) {
        requireAllowedUrl(url)
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/octet-stream")
            .header("User-Agent", "Nuanke/${BuildConfig.VERSION_NAME}")
            .build()
        val downloadContext = currentCoroutineContext()
        fetch(request, metadata = false) { body ->
            output.outputStream().use { sink -> body.byteStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    downloadContext.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    check(total <= 128L * 1024 * 1024) { "更新包超出大小限制" }
                    sink.write(buffer, 0, read)
                }
            } }
        }
    }

    private fun requireAllowedUrl(raw: String) = UpdatePolicy.requireAllowedUrl(raw)

    private fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            check(output.size() + read <= limit) { "更新信息超出大小限制" }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    @Suppress("DEPRECATION")
    private fun installedCertificateDigests(): Set<String> {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES,
        )
        val signingInfo = info.signingInfo ?: error("当前安装包没有签名")
        return signingInfo.apkContentsSigners.mapTo(mutableSetOf()) { sha256(it.toByteArray()) }
    }

    @Suppress("DEPRECATION")
    private fun apkCertificateDigests(apk: File, expectedVersion: String): Set<String> {
        val info = context.packageManager.getPackageArchiveInfo(
            apk.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES,
        ) ?: error("无法读取更新包信息")
        check(info.packageName == context.packageName) { "更新包不是暖刻" }
        check(info.longVersionCode > BuildConfig.VERSION_CODE && info.versionName == expectedVersion) { "更新包版本不符或不是升级版本" }
        val signingInfo = info.signingInfo ?: error("更新包没有签名")
        return signingInfo.apkContentsSigners.mapTo(mutableSetOf()) { sha256(it.toByteArray()) }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

}
