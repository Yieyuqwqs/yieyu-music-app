package com.yieyu.core.domain

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.downloadQualityNote
import com.yieyu.core.domain.model.downloadQualityOptions
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载音质可选档位必须与解析服务实际支持对齐：
 * 给假档位（点了必失败还不说明）比不给更糟。
 */
class DownloadQualityOptionsTest {

    @Test
    fun netease_allFiveTiersTested_noUntestedNote() {
        val options = MusicPlatform.NETEASE.downloadQualityOptions()
        assertEquals(AudioQuality.entries, options.map { it.quality })
        assertTrue(options.none { it.note?.contains("未逐档实测") == true })
        assertNull(MusicPlatform.NETEASE.downloadQualityNote())
    }

    @Test
    fun unconnectedPlatforms_noOptionsAndExplained() {
        for (platform in listOf(MusicPlatform.FANQIE)) {
            assertTrue(platform.downloadQualityOptions().isEmpty())
            assertNotNull(platform.downloadQualityNote())
        }
    }

    /** 直连平台只给直连真有的档位，不给下不到的无损假档位 */
    @Test
    fun directPlatforms_onlyRealTiers() {
        for (platform in listOf(
            MusicPlatform.KUGOU,
            MusicPlatform.QISHUI,
            MusicPlatform.JOOX,
        )) {
            assertEquals(
                listOf(AudioQuality.STANDARD, AudioQuality.HIGH),
                platform.downloadQualityOptions().map { it.quality },
            )
            assertNotNull(platform.downloadQualityNote())
        }
        assertEquals(
            listOf(AudioQuality.STANDARD, AudioQuality.HIGH, AudioQuality.FLAC),
            MusicPlatform.QQ.downloadQualityOptions().map { it.quality },
        )
        // 哔哩 FLAC 是 Hi-Res(30251)，要大会员登录+视频有 Hi-Res 源，
        // 档位说明必须把条件写清，不能当无条件无损卖
        val bilibili = MusicPlatform.BILIBILI.downloadQualityOptions()
        assertEquals(
            listOf(AudioQuality.STANDARD, AudioQuality.HIGH, AudioQuality.FLAC),
            bilibili.map { it.quality },
        )
        assertTrue(
            bilibili.last().note?.contains("大会员") == true,
        )
        assertNotNull(MusicPlatform.BILIBILI.downloadQualityNote())
    }

    @Test
    fun kuwo_highTiersMarkedUntested() {
        val options = MusicPlatform.KUWO.downloadQualityOptions()
        assertEquals(AudioQuality.entries, options.map { it.quality })
        val highTiers = options.filter { it.quality.ordinal > AudioQuality.HIGH.ordinal }
        assertTrue(highTiers.all { it.note?.contains("未逐档实测") == true })
        assertNull(MusicPlatform.KUWO.downloadQualityNote())
    }

    @Test
    fun directPlatforms_carryPlatformNote() {
        assertTrue(MusicPlatform.QQ.downloadQualityNote()?.contains("登录") == true)
        assertTrue(MusicPlatform.KUGOU.downloadQualityNote()?.contains("VIP") == true)
        assertTrue(MusicPlatform.QISHUI.downloadQualityNote()?.contains("加密") == true)
        assertTrue(MusicPlatform.JOOX.downloadQualityNote()?.contains("地区受限") == true)
    }
}
