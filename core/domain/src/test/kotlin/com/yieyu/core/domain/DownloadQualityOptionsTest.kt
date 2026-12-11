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
    fun unresolvablePlatforms_noOptionsAndExplained() {
        for (platform in listOf(MusicPlatform.BILIBILI, MusicPlatform.JOOX, MusicPlatform.FANQIE)) {
            assertTrue(platform.downloadQualityOptions().isEmpty())
            assertNotNull(platform.downloadQualityNote())
        }
    }

    @Test
    fun otherResolvablePlatforms_highTiersMarkedUntested() {
        for (platform in listOf(
            MusicPlatform.KUWO,
            MusicPlatform.QISHUI,
            MusicPlatform.QQ,
            MusicPlatform.KUGOU,
        )) {
            val options = platform.downloadQualityOptions()
            assertEquals(AudioQuality.entries, options.map { it.quality })
            val highTiers = options.filter {
                it.quality.ordinal > AudioQuality.HIGH.ordinal
            }
            assertTrue(highTiers.all { it.note?.contains("未逐档实测") == true })
            val lowTiers = options.filter {
                it.quality.ordinal <= AudioQuality.HIGH.ordinal
            }
            assertTrue(lowTiers.all { it.note == null })
        }
    }

    @Test
    fun blockedAndEncryptedPlatforms_carryPlatformNote() {
        assertTrue(
            MusicPlatform.QQ.downloadQualityNote()?.contains("403") == true,
        )
        assertTrue(
            MusicPlatform.KUGOU.downloadQualityNote()?.contains("403") == true,
        )
        assertTrue(
            MusicPlatform.QISHUI.downloadQualityNote()?.contains("加密") == true,
        )
        assertNull(MusicPlatform.KUWO.downloadQualityNote())
    }
}
