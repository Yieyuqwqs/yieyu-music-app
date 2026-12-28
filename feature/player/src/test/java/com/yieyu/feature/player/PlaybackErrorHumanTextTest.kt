package com.yieyu.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import com.yieyu.feature.player.sections.playbackErrorHumanText

/** 播放错误人话表：原文只认标记、只出表内文案，技术细节与敏感串永不回显到界面。 */
class PlaybackErrorHumanTextTest {

    @Test
    fun noError_noText() {
        assertNull(playbackErrorHumanText(null))
        assertNull(playbackErrorHumanText(""))
        assertNull(playbackErrorHumanText("   "))
    }

    @Test
    fun sceneMessages_winOverGenericCategories() {
        // 已跳过带通道明细时先说跳过，不被明细里的超时抢走
        assertEquals(
            "这首没播成，已跳到下一首",
            playbackErrorHumanText("「山丘」播放失败，已跳过（网关超时 timeout）"),
        )
        assertEquals(
            "音质切换没成功",
            playbackErrorHumanText("音质切换失败：HTTP 403"),
        )
        assertEquals(
            "上次的播放没恢复上",
            playbackErrorHumanText("恢复播放地址失败：解析失败，点播放重试"),
        )
    }

    @Test
    fun knownCategories_mapToHumanText() {
        assertEquals(
            "拿到的是加密音频，这首暂时播不出，换低一档音质再试",
            playbackErrorHumanText("拿到的是加密直链，解密后仍播不出"),
        )
        assertEquals(
            "这首只有试听片段，完整版暂时拿不到",
            playbackErrorHumanText("付费/VIP 只有试听"),
        )
        assertEquals(
            "这首需要会员才能播",
            playbackErrorHumanText("需要 VIP 会员"),
        )
        assertEquals(
            "这首受版权或地区限制，暂时播不了",
            playbackErrorHumanText("无版权或地区受限"),
        )
        assertEquals(
            "请求太频繁了，稍等一会儿再试",
            playbackErrorHumanText("请求过于频繁，稍后再试"),
        )
        assertEquals(
            "解析服务没通过验证，检查设置里的解析配置",
            playbackErrorHumanText("网关不支持匿名 HTTP 403"),
        )
        assertEquals(
            "网络不太顺畅，检查网络后重试",
            playbackErrorHumanText("UnknownHostException: Unable to resolve host"),
        )
        assertEquals(
            "这首的音频格式暂时播不了",
            playbackErrorHumanText("ERROR_CODE_DECODING_FORMAT_UNSUPPORTED"),
        )
        assertEquals(
            "没找到这首的播放地址",
            playbackErrorHumanText("取不到播放直链 code=404"),
        )
    }

    @Test
    fun unknownError_fallsBackWithoutEchoingRaw() {
        val raw = "ExoPlaybackException https://example.invalid/a.mp3?token=secret123"
        val human = playbackErrorHumanText(raw)
        assertEquals("这首没播成", human)
        assertFalse(human.orEmpty().contains("secret123"))
        assertFalse(human.orEmpty().contains("http"))
    }

    @Test
    fun englishMarkers_caseInsensitive() {
        assertEquals(
            "请求太频繁了，稍等一会儿再试",
            playbackErrorHumanText("Too Many Requests"),
        )
        assertEquals(
            "网络不太顺畅，检查网络后重试",
            playbackErrorHumanText("Socket Timeout"),
        )
    }
}
