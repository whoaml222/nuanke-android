package com.nuanke.focus.update

import com.nuanke.focus.BuildConfig
import com.nuanke.focus.domain.UpdatePolicy
import com.nuanke.focus.domain.Versioning
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class UpdateFailure(val hint: String) : IOException()

internal object ReleaseMetadata {
    val page = "https://github.com/${BuildConfig.UPDATE_REPOSITORY}/releases/latest"

    fun parse(body: String, installed: String = BuildConfig.VERSION_NAME): UpdateCheckResult {
        val root = Json.parseToJsonElement(body).jsonObject
        check(root.field("draft") == "false" && root.field("prerelease") == "false")
        val tag = root.field("tag_name")
        val version = tag.removePrefix("v")
        UpdatePolicy.requireVersion(version)
        check(tag == "v$version")
        if (!Versioning.isNewer(version, installed)) return UpdateCheckResult.UpToDate
        val apk = "nuanke-$tag.apk"
        val assets = root["assets"]?.jsonArray.orEmpty()
        fun urlFor(name: String): String {
            val asset = assets.singleOrNull { it.jsonObject.field("name") == name }?.jsonObject
            if (asset == null || asset.field("state") != "uploaded") {
                throw UpdateFailure("新版安装包或校验文件还未就绪，请稍后再试。")
            }
            val url = asset.field("browser_download_url")
            check(url == "https://github.com/${BuildConfig.UPDATE_REPOSITORY}/releases/download/$tag/$name")
            return url
        }
        return UpdateCheckResult.Available(ReleaseInfo(version, root.field("name").ifBlank { tag },
            root.field("body"), urlFor(apk), urlFor("$apk.sha256")))
    }

    fun checksum(text: String, version: String): String {
        val fields = text.trim().split(Regex("\\s+"))
        if (fields.size !in 1..2 || !fields[0].matches(Regex("[a-fA-F0-9]{64}")) ||
            (fields.size == 2 && fields[1].removePrefix("*") != "nuanke-v$version.apk")
        ) throw UpdateFailure("校验文件与版本不符，已停止更新。")
        return fields.first().lowercase()
    }

    fun errorMessage(error: Throwable): String = when (error) {
        is UpdateFailure -> error.hint
        is InterruptedIOException -> "连接 GitHub 超时，请切换网络后重试。"
        is UnknownHostException -> "暂时无法连接 GitHub，请检查网络后重试。"
        is SSLException -> "无法验证 GitHub 的安全连接，请检查系统时间和网络。"
        is java.io.FileNotFoundException -> "无法保存安装包，请检查手机剩余空间。"
        is IOException -> "传输中断，请检查网络和手机剩余空间后重试。"
        else -> "无法验证更新信息或安装包，请稍后重试。"
    }

    private fun JsonObject.field(key: String) = this[key]?.jsonPrimitive?.content.orEmpty()
}
