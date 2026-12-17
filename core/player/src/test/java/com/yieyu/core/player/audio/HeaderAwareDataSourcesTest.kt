package com.yieyu.core.player.audio

import com.yieyu.core.domain.util.RangeResponseValidator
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
    fun legacyStreamingPolicy_matchesOldPlayableDefaults() {
        // 旧版（ad58da5）拉流：跨协议重定向跟随 + 连接 20s / 读 25s。秒播批关重定向、压超时后真机放不了歌，
        // 钉住旧值防再漂移。
        assertTrue(LegacyStreamingPolicy.ALLOW_CROSS_PROTOCOL_REDIRECTS)
        assertEquals(20_000, LegacyStreamingPolicy.CONNECT_TIMEOUT_MS)
        assertEquals(25_000, LegacyStreamingPolicy.READ_TIMEOUT_MS)
    }

    @Test
    fun headerRegistry_emptyNewRegistrationKeepsOldHeaders() {
        val registry = HeaderRegistry()
        val url = "https://cdn.example.com/a.m4a"
        val headers = mapOf("Referer" to "https://www.bilibili.com/")
        assertEquals(headers, registry.effective(url, headers))
        // 同 URL 重解析登记空头：保留旧头，不冲掉防盗链 Referer
        assertEquals(headers, registry.effective(url, emptyMap()))
        // 非空新头正常覆盖
        val updated = mapOf("Referer" to "https://other.example/")
        assertEquals(updated, registry.effective(url, updated))
        // 从没登记过的 URL 空头就是空头
        assertTrue(registry.effective("https://cdn.example.com/b.m4a", emptyMap()).isEmpty())
    }

    @Test
    fun headerRegistry_capacityOffsetsMainBackupDoubleWrite() {
        // UrlResolver 缓存 64 首、headers 主+备双写；本表 128 同口径，
        // 备用条目不把主链条目挤出去
        assertEquals(128, HeaderRegistry.DEFAULT_CAPACITY)
        val registry = HeaderRegistry(capacity = 4)
        repeat(4) { i ->
            registry.effective("https://cdn.example.com/$i.m4a", mapOf("Referer" to "r$i"))
        }
        assertEquals(4, registry.size())
        // 第 5 条进来淘汰最久未用的第 0 条
        registry.effective("https://cdn.example.com/4.m4a", mapOf("Referer" to "r4"))
        assertEquals(4, registry.size())
        assertTrue(
            registry.effective("https://cdn.example.com/0.m4a", emptyMap()).isEmpty(),
        )
        assertEquals(
            mapOf("Referer" to "r4"),
            registry.effective("https://cdn.example.com/4.m4a", emptyMap()),
        )
    }

    @Test
    fun networkBytesAggregator_batchesUntilThresholdAndFlushesRemainder() {
        val aggregator = NetworkBytesAggregator(thresholdBytes = 100)
        // Loader 线程每块只累加，攒够阈值才交出去一次（移线程上报）
        assertNull(aggregator.add(40))
        assertNull(aggregator.add(40))
        assertEquals(120L, aggregator.add(40))
        // close/重开 flush 余量；无余量不报
        assertNull(aggregator.flush())
        assertNull(aggregator.add(30))
        assertEquals(30L, aggregator.flush())
        assertNull(aggregator.flush())
        // 非正字节不计
        assertNull(aggregator.add(0))
        assertNull(aggregator.add(-1))
        assertNull(aggregator.flush())
    }

    @Test
    fun networkBytesAggregator_defaultThresholdIs256Kb() {
        assertEquals(256L * 1024, NetworkBytesAggregator.FLUSH_THRESHOLD_BYTES)
    }

    @Test
    fun rangeObservation_countsAnomaliesNeverBlocks() {
        // 观测式校验：作恶响应只计数上报，open 的返回值/播放路径不动
        RangeAnomalyCounter.resetForTest()
        val evil = observeRangeResponse(
            position = 400,
            requestedLength = null,
            headers = mapOf(
                "Content-Range" to listOf("bytes 0-999/1000"),
                "Content-Encoding" to listOf("gzip"),
            ),
        )
        assertEquals(
            setOf(
                RangeResponseValidator.Anomaly.CONTENT_RANGE_START_MISMATCH,
                RangeResponseValidator.Anomaly.RANGE_GZIP,
            ),
            evil.anomalies,
        )
        assertEquals(
            1L,
            RangeAnomalyCounter.count(
                RangeResponseValidator.Anomaly.CONTENT_RANGE_START_MISMATCH,
            ),
        )
        assertEquals(1L, RangeAnomalyCounter.count(RangeResponseValidator.Anomaly.RANGE_GZIP))
        val clean = observeRangeResponse(
            position = 400,
            requestedLength = null,
            headers = mapOf("Content-Range" to listOf("bytes 400-999/1000")),
        )
        assertTrue(clean.anomalies.isEmpty())
        assertFalse(
            RangeAnomalyCounter.snapshot().containsKey(
                RangeResponseValidator.Anomaly.RANGE_IGNORED,
            ),
        )
    }

    @Test
    fun legacyStreamingPolicy_goldenValues() {
        assertTrue(LegacyStreamingPolicy.ALLOW_CROSS_PROTOCOL_REDIRECTS)
        assertEquals(20_000, LegacyStreamingPolicy.CONNECT_TIMEOUT_MS)
        assertEquals(25_000, LegacyStreamingPolicy.READ_TIMEOUT_MS)
    }

    @Test
    fun headerRegistry_emptyFreshKeepsOld() {
        val registry = HeaderRegistry()
        assertEquals(mapOf("Referer" to "a"), registry.effective("u", mapOf("Referer" to "a")))
        assertEquals(mapOf("Referer" to "a"), registry.effective("u", emptyMap()))
        assertEquals(1, registry.size())
    }

    @Test
    fun headerRegistry_freshOverridesOld() {
        val registry = HeaderRegistry()
        registry.effective("u", mapOf("Referer" to "a"))
        assertEquals(mapOf("Referer" to "b"), registry.effective("u", mapOf("Referer" to "b")))
        assertEquals(emptyMap<String, String>(), registry.effective("v", emptyMap()))
    }

    @Test
    fun requestHeaderPolicy_explicitUaWins() {
        val resolved = RequestHeaderPolicy.resolve(
            mapOf("user-agent" to "explicit", "Referer" to "r"), "fallback",
        )
        assertEquals("explicit", resolved.userAgent)
        assertEquals(mapOf("Referer" to "r"), resolved.properties)
    }

    @Test
    fun requestHeaderPolicy_fallbackUaWhenBlank() {
        val resolved = RequestHeaderPolicy.resolve(mapOf("User-Agent" to " "), "fallback")
        assertEquals("fallback", resolved.userAgent)
        assertEquals(emptyMap<String, String>(), resolved.properties)
        assertEquals("fallback", RequestHeaderPolicy.resolve(emptyMap(), "fallback").userAgent)
    }
}
