package com.yieyu.core.network.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 明文策略的四条真值（纯函数，不碰 Android）。
 *
 * 为什么值得单测：这条逻辑一旦反过来，用户的表现是"https 全失败"或
 * "http 悄悄放行"——前者当场发现，后者永远发现不了。
 */
class CleartextPolicyTest {

    @Test
    fun https_isNeverBlocked() {
        assertFalse(CleartextPolicy.shouldBlock(isHttps = true, allowCleartext = false))
        assertFalse(CleartextPolicy.shouldBlock(isHttps = true, allowCleartext = true))
    }

    @Test
    fun http_isBlockedByDefault() {
        assertTrue(CleartextPolicy.shouldBlock(isHttps = false, allowCleartext = false))
    }

    @Test
    fun http_passesOnlyWhenUserOptedIn() {
        assertFalse(CleartextPolicy.shouldBlock(isHttps = false, allowCleartext = true))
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
    fun explain_tellsUserHowToAllow() {
        val text = CleartextPolicy.explain("http://example.com/song.mp3")
        assertTrue("错误文案必须包含地址，否则用户不知道拦的是哪条", text.contains("http://example.com/song.mp3"))
        assertTrue("错误文案必须告诉用户怎么放行", text.contains("允许明文 http"))
        assertTrue("错误文案必须说明原因", text.contains("替换"))
    }
}
