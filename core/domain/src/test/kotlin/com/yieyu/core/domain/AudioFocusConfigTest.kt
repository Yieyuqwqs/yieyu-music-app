package com.yieyu.core.domain

import com.yieyu.core.domain.model.SmartCacheSettings
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.AudioFocusConfig
import com.yieyu.core.domain.repository.PlaybackOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * duck 音量可调的纯映射契约：百分比钳制 5%–80%、默认 20%
 * （与旧固定 DUCK_FACTOR 同口径，存量用户听感不变），
 * Policy 的目标系数经配置映射，状态机本身不动。
 */
class AudioFocusConfigTest {

    @Test
    fun defaultDuckPercent_matchesLegacyFixedFactor() {
        assertEquals(20, AudioFocusConfig().duckPercent)
        assertEquals(0.2f, AudioFocusConfig().duckFactor, 0.0001f)
        assertEquals(AudioFocusBehavior.PAUSE, AudioFocusConfig().behavior)
        assertTrue(AudioFocusConfig().pauseOnNoisy)
    }

    @Test
    fun duckPercent_clampedToRange() {
        assertEquals(5, AudioFocusConfig(duckPercent = 0).normalized().duckPercent)
        assertEquals(5, AudioFocusConfig(duckPercent = -30).normalized().duckPercent)
        assertEquals(80, AudioFocusConfig(duckPercent = 100).normalized().duckPercent)
        assertEquals(80, AudioFocusConfig(duckPercent = 81).normalized().duckPercent)
        assertEquals(45, AudioFocusConfig(duckPercent = 45).normalized().duckPercent)
        // duckFactor 读数本身也钳制：脏值不经 normalized 也喂不出界
        assertEquals(0.05f, AudioFocusConfig(duckPercent = 1).duckFactor, 0.0001f)
        assertEquals(0.8f, AudioFocusConfig(duckPercent = 999).duckFactor, 0.0001f)
    }

    @Test
    fun mapDuckTarget_onlyMapsDuckedState() {
        val config = AudioFocusConfig(duckPercent = 35)
        // Policy 压低目标（旧固定 0.2）映射成用户百分比
        assertEquals(0.35f, config.mapDuckTarget(0.2f), 0.0001f)
        // 未压低（1f）原样，切换百分比不能把正常音量压下去
        assertEquals(1f, config.mapDuckTarget(1f), 0.0001f)
        // 脏输入回退不压
        assertEquals(1f, config.mapDuckTarget(Float.NaN), 0.0001f)
    }

    @Test
    fun playbackOptionsNormalized_clampsDuckPercent() {
        val options = PlaybackOptions(
            audioFocusConfig = AudioFocusConfig(
                behavior = AudioFocusBehavior.DUCK,
                duckPercent = 200,
            ),
        ).normalized()
        assertEquals(80, options.audioFocusConfig.duckPercent)
        assertEquals(AudioFocusBehavior.DUCK, options.audioFocusConfig.behavior)
    }

    @Test
    fun smartCacheSettingsSanitize_preservesStoreLocation() {
        val sanitized = SmartCacheSettings.sanitize(
            SmartCacheSettings(limitMb = 700, storeInFilesDir = true),
        )
        assertTrue(sanitized.storeInFilesDir)
        assertTrue(sanitized.limitMb in SmartCacheSettings.LIMIT_OPTIONS_MB)
    }
}
