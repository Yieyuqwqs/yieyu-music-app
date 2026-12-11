package com.yieyu.core.player.audio

import com.yieyu.core.player.UrlNotReadyException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeaderAwareDataSourcesTest {

    @Test
    fun explicitUserAgent_winsOverDefault() {
        val resolved = RequestHeaderPolicy.resolve(
            headers = mapOf(
                "User-Agent" to "Bilibili/1.0",
                "Referer" to "https://www.bilibili.com/",
            ),
            fallbackUserAgent = "DefaultUA/1.0",
        )
        assertEquals("Bilibili/1.0", resolved.userAgent)
        // UA 摘出后其余头原样保留，properties 里不再有 UA 防重复头
        assertEquals(mapOf("Referer" to "https://www.bilibili.com/"), resolved.properties)
    }

    @Test
    fun explicitUserAgent_caseInsensitiveAndDeduped() {
        val resolved = RequestHeaderPolicy.resolve(
            headers = linkedMapOf(
                "user-agent" to "First/1.0",
                "USER-AGENT" to "Second/2.0",
                "Cookie" to "a=b",
            ),
            fallbackUserAgent = "DefaultUA/1.0",
        )
        assertEquals("First/1.0", resolved.userAgent)
        assertEquals(mapOf("Cookie" to "a=b"), resolved.properties)
    }

    @Test
    fun noOrBlankUserAgent_fallsBackToDefault() {
        assertEquals(
            "DefaultUA/1.0",
            RequestHeaderPolicy.resolve(
                mapOf("Referer" to "https://x/"),
                "DefaultUA/1.0",
            ).userAgent,
        )
        val blank = RequestHeaderPolicy.resolve(
            mapOf("User-Agent" to "  "),
            "DefaultUA/1.0",
        )
        assertEquals("DefaultUA/1.0", blank.userAgent)
        assertTrue(blank.properties.isEmpty())
    }

    @Test
    fun backupToTry_onlyOnceDifferentHttpUrl() {
        assertEquals(
            "https://cdn-b/x.m4a",
            BackupUrlPolicy.backupToTry(
                "https://cdn-a/x.m4a", "https://cdn-b/x.m4a", alreadyTried = false,
            ),
        )
        // 已切过一次：不再切，备用链失败原样上抛进自愈链
        assertNull(
            BackupUrlPolicy.backupToTry(
                "https://cdn-a/x.m4a", "https://cdn-b/x.m4a", alreadyTried = true,
            ),
        )
        // 备用与主链相同 / 为空 / 非 http：不切
        assertNull(
            BackupUrlPolicy.backupToTry(
                "https://cdn-a/x.m4a", "https://cdn-a/x.m4a", alreadyTried = false,
            ),
        )
        assertNull(BackupUrlPolicy.backupToTry("https://cdn-a/x.m4a", null, false))
        assertNull(BackupUrlPolicy.backupToTry("https://cdn-a/x.m4a", "  ", false))
        assertNull(
            BackupUrlPolicy.backupToTry("https://cdn-a/x.m4a", "file:///x.m4a", false),
        )
    }

    @Test
    fun switchableFailure_ioOnlyNotUrlNotReady() {
        assertTrue(BackupUrlPolicy.isSwitchableFailure(IOException("HTTP 403")))
        // 懒解析未就绪走 warmUp 重解析，切备用链会掩盖它
        assertFalse(
            BackupUrlPolicy.isSwitchableFailure(UrlNotReadyException("NETEASE|1")),
        )
        assertFalse(BackupUrlPolicy.isSwitchableFailure(IllegalStateException("x")))
    }
}
