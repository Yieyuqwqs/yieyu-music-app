package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 明文策略真值表（纯函数，不碰 Android）。 */
class CleartextPolicyTest {

    @Test
    fun https_isNeverBlocked() {
        assertFalse(CleartextPolicy.shouldBlock(isHttps = true, allowCleartext = false))
        assertFalse(CleartextPolicy.shouldBlock(isHttps = true, allowCleartext = true))
        assertFalse(
            CleartextPolicy.shouldBlock(
                isHttps = true,
                allowCleartext = false,
                host = "cdn.example.com",
            ),
        )
    }

    @Test
    fun publicHttp_isBlockedByDefaultAndAllowedWhenOptedIn() {
        assertTrue(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = false,
                host = "gateway.example.com",
            ),
        )
        assertFalse(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = true,
                host = "gateway.example.com",
            ),
        )
        // 没给 host 时按公网处理（fail closed）
        assertTrue(CleartextPolicy.shouldBlock(isHttps = false, allowCleartext = false))
    }

    @Test
    fun localAndLanHttp_passWithoutOptIn() {
        // 本地 Go 网关确切形态 + 常见局域网形态：开关关着也放行
        val localHosts = listOf(
            "127.0.0.1",
            "127.0.0.2",
            "localhost",
            "gateway.localhost",
            "192.168.1.10",
            "10.0.0.5",
            "172.16.0.9",
            "172.31.255.1",
            "169.254.1.2",
            "100.64.0.1", // Tailscale 虚拟局域网
            "nas.local",
            "::1",
            "[::1]",
            "fe80::1",
            "fd00::1",
            "::ffff:127.0.0.1",
            "0.0.0.0",
        )
        for (host in localHosts) {
            assertFalse(
                "$host 应自动放行",
                CleartextPolicy.shouldBlock(isHttps = false, allowCleartext = false, host = host),
            )
            assertTrue("$host 应判为本机/局域网", CleartextPolicy.isLocalOrPrivateHost(host))
        }
    }

    @Test
    fun lookalikePublicHosts_areNotLocal() {
        // 长得像内网的公网域名/含糊形态一律按公网处理
        val publicHosts = listOf(
            "127.0.0.1.evil.com",
            "192.168.evil.com",
            "localhost.evil.com",
            "evil-localhost.com",
            "notlocalhost",
            "172.32.0.1", // 172.16/12 之外
            "100.128.0.1", // CGNAT 之外
            "8.8.8.8",
            "010.0.0.1", // 前导零形态含糊，fail closed
            "256.0.0.1",
            "example.com",
            "",
        )
        for (host in publicHosts) {
            assertTrue(
                "$host 应按公网拦截",
                CleartextPolicy.shouldBlock(isHttps = false, allowCleartext = false, host = host),
            )
            assertFalse("$host 不应判为本机/局域网", CleartextPolicy.isLocalOrPrivateHost(host))
        }
    }

    @Test
    fun kugouSearchHost_isWhitelistedForCleartext() {
        // 酷狗搜索 https 实测不通、只有 http；只精确放行这一个域名
        assertFalse(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = false,
                host = "mobilecdn.kugou.com",
            ),
        )
        // 子域名/仿冒域名不在白名单
        assertTrue(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = false,
                host = "mobilecdn.kugou.com.evil.com",
            ),
        )
        assertTrue(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = false,
                host = "www.kugou.com",
            ),
        )
    }

    @Test
    fun builtInGateway_isExactHostAndPortOnly() {
        assertFalse(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = false,
                host = "47.93.170.110",
                port = 18083,
            ),
        )
        assertTrue(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = false,
                host = "47.93.170.110",
                port = 8080,
            ),
        )
        assertTrue(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = false,
                host = "47.93.170.110",
                port = 8081,
            ),
        )
        assertTrue(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = false,
                host = "47.93.170.110",
            ),
        )
        assertTrue(
            CleartextPolicy.shouldBlock(
                isHttps = false,
                allowCleartext = false,
                host = "47.93.170.111",
                port = 8080,
            ),
        )
    }

    @Test
    fun shouldBlockUrl_judgesWholeUrl() {
        assertFalse(CleartextPolicy.shouldBlockUrl("http://127.0.0.1:1101/api/v0/", false))
        assertFalse(CleartextPolicy.shouldBlockUrl("http://192.168.1.10:1101/song.mp3", false))
        assertFalse(CleartextPolicy.shouldBlockUrl("https://cdn.example.com/song.mp3", false))
        assertTrue(CleartextPolicy.shouldBlockUrl("http://cdn.example.com/song.mp3", false))
        assertFalse(CleartextPolicy.shouldBlockUrl("http://cdn.example.com/song.mp3", true))
        assertFalse(
            CleartextPolicy.shouldBlockUrl(
                "http://47.93.170.110:18083/yieyu/v1/resolve",
                false,
            ),
        )
        assertTrue(
            CleartextPolicy.shouldBlockUrl(
                "http://47.93.170.110:8081/api/v0/url/wy/1/128k",
                false,
            ),
        )
        assertTrue(
            CleartextPolicy.shouldBlockUrl(
                "http://47.93.170.110/api/v0/url/wy/1/128k",
                false,
            ),
        )
        // 非 http(s) / 解析不出 host：拦
        assertTrue(CleartextPolicy.shouldBlockUrl("file:///tmp/song.mp3", true))
        assertTrue(CleartextPolicy.shouldBlockUrl("not a url", true))
    }

    @Test
    fun toHttps_upgradesPublicHttpOnly() {
        // 脚本/网关回的公网 http 直链统一升级（真机形态：网易云 m8 CDN）
        assertEquals(
            "https://m8.music.126.net/abc/song.mp3",
            CleartextPolicy.toHttps("http://m8.music.126.net/abc/song.mp3"),
        )
        assertEquals(
            "https://cdn.example.com/song.mp3?sign=x",
            CleartextPolicy.toHttps("HTTP://cdn.example.com/song.mp3?sign=x"),
        )
        // 本地/局域网没有 https 可升，原样保留
        assertEquals(
            "http://127.0.0.1:1101/song.mp3",
            CleartextPolicy.toHttps("http://127.0.0.1:1101/song.mp3"),
        )
        assertEquals(
            "http://192.168.1.10:1101/song.mp3",
            CleartextPolicy.toHttps("http://192.168.1.10:1101/song.mp3"),
        )
        assertEquals(
            "http://nas.local/song.mp3",
            CleartextPolicy.toHttps("http://nas.local/song.mp3"),
        )
        assertEquals(
            "http://47.93.170.110:18083/api/v1/file/song.mp3",
            CleartextPolicy.toHttps("http://47.93.170.110:18083/api/v1/file/song.mp3"),
        )
        assertEquals(
            "https://47.93.170.110:8081/api/v1/file/song.mp3",
            CleartextPolicy.toHttps("http://47.93.170.110:8081/api/v1/file/song.mp3"),
        )
        // 已是 https 不动
        assertEquals(
            "https://cdn.example.com/song.mp3",
            CleartextPolicy.toHttps("https://cdn.example.com/song.mp3"),
        )
    }

    @Test
    fun explain_tellsUserHowToAllow() {
        val text = CleartextPolicy.explain("http://example.com/song.mp3")
        assertTrue("错误文案必须包含地址，否则用户不知道拦的是哪条", text.contains("http://example.com/song.mp3"))
        assertTrue("错误文案必须告诉用户怎么放行", text.contains("允许明文 http"))
        assertTrue("错误文案必须说明原因", text.contains("替换"))
        assertTrue("错误文案必须说明内置网关不用开开关", text.contains("内置夜雨解析"))
    }
}
