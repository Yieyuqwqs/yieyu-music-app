package com.yieyu.music

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 扫码确认直达的纯逻辑：只有 https 确认链接才给按钮，图片码/令牌串不给假入口 */
class QrConfirmTargetTest {

    @Test
    fun netease_loginUrlTargetsOfficialApp() {
        val target = qrConfirmTarget(
            MusicPlatform.NETEASE,
            "https://music.163.com/login?codekey=abc123",
        )
        assertEquals("https://music.163.com/login?codekey=abc123", target?.url)
        assertEquals("com.netease.cloudmusic", target?.packageName)
    }

    @Test
    fun bilibili_scanUrlTargetsOfficialApp() {
        val target = qrConfirmTarget(
            MusicPlatform.BILIBILI,
            "https://passport.bilibili.com/h5-app/passport/login/scan?qrcode_key=abc123",
        )
        assertEquals("tv.danmaku.bili", target?.packageName)
    }

    @Test
    fun kugouAndQishui_httpsTargetsOfficialApps() {
        assertEquals(
            "com.kugou.android",
            qrConfirmTarget(MusicPlatform.KUGOU, "https://example.kugou.com/qr")?.packageName,
        )
        assertEquals(
            "com.luna.music",
            qrConfirmTarget(MusicPlatform.QISHUI, "https://passport.example.com/qr")?.packageName,
        )
    }

    @Test
    fun qq_imageCodeHasNoConfirmButton() {
        assertNull(qrConfirmTarget(MusicPlatform.QQ, null))
        assertNull(
            qrConfirmTarget(MusicPlatform.QQ, "https://ssl.ptlogin2.qq.com/ptqrshow"),
        )
    }

    @Test
    fun nonHttpsOrTokenStringHasNoConfirmButton() {
        assertNull(qrConfirmTarget(MusicPlatform.KUGOU, "5e47428a538b95ec3629374a00227600"))
        assertNull(qrConfirmTarget(MusicPlatform.NETEASE, "http://music.163.com/login"))
        assertNull(qrConfirmTarget(MusicPlatform.BILIBILI, "   "))
        assertNull(qrConfirmTarget(MusicPlatform.BILIBILI, null))
    }
}
