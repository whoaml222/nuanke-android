package com.nuanke.focus.update

import com.nuanke.focus.BuildConfig
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test

class ReleaseMetadataTest {
    private val base = "https://github.com/${BuildConfig.UPDATE_REPOSITORY}/releases/download/v0.3.2/"
    private val apk = "nuanke-v0.3.2.apk"
    private fun asset(name: String) =
        """{"name":"$name","state":"uploaded","browser_download_url":"$base$name"}"""
    private fun payload(vararg names: String) =
        """{"draft":false,"prerelease":false,"tag_name":"v0.3.2","assets":[${names.joinToString { asset(it) }}]}"""

    @Test fun `published pair selected by exact version regardless of ordering`() {
        val json = payload("other.apk", "$apk.sha256", "other.sha256", apk)
        val result = ReleaseMetadata.parse(json, "0.3.1") as UpdateCheckResult.Available
        assertEquals("$base$apk", result.release.apkUrl)
        assertEquals("$base$apk.sha256", result.release.sha256Url)
        assertEquals(UpdateCheckResult.UpToDate, ReleaseMetadata.parse(payload(), "0.3.2"))
    }

    @Test fun `reject incomplete ambiguous redirected and preview releases`() {
        val valid = payload(apk, "$apk.sha256")
        listOf(payload(apk), payload(apk, apk, "$apk.sha256"), payload(apk, "old.sha256"),
            valid.replace("uploaded", "new"), valid.replace(base, "https://github.com/elsewhere/"),
            valid.replace("false", "true"), valid.replace("v0.3.2", "v../0.3.2")
        ).forEach { json -> assertTrue(runCatching { ReleaseMetadata.parse(json, "0.3.1") }.isFailure) }
    }

    @Test fun `sidecar cannot silently select a hash for the wrong file`() {
        val hash = "ab".repeat(32)
        assertEquals(hash, ReleaseMetadata.checksum("$hash  $apk\n", "0.3.2"))
        assertEquals(hash, ReleaseMetadata.checksum(hash.uppercase(), "0.3.2"))
        listOf("$hash  old.apk", "$hash\n$hash", "a$hash", "bad").forEach {
            assertThrows(UpdateFailure::class.java) { ReleaseMetadata.checksum(it, "0.3.2") }
        }
    }

    @Test fun `network messages are localized and do not leak raw errors`() {
        assertTrue(ReleaseMetadata.errorMessage(SocketTimeoutException("timeout")).contains("超时"))
        assertTrue(ReleaseMetadata.errorMessage(UnknownHostException("details")).contains("网络"))
        assertFalse(ReleaseMetadata.errorMessage(IllegalStateException("private")).contains("private"))
    }
}
