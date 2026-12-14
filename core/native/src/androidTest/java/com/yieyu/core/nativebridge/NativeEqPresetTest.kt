package com.yieyu.core.nativebridge

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 10 组 31 段原生曲线的仪器测试（唯一真相在 `dsp/eq31_presets.h`）。 */
class NativeEqPresetTest {

    private val bands = NativeAudioBridge.EQ_PRESET_BANDS

    @Test
    fun bridgeLoadsAndKnowsNinePresets() {
        assertTrue("libyieyu_native 没加载", NativeAudioBridge.isAvailable)
        assertEquals("内置曲线组数变了：界面与 C 侧会不同步", 10, NativeAudioBridge.eqPresetCount)
    }

    @Test
    fun everyPresetHasThirtyOneBandsWithinRange() {
        for (preset in 0 until NativeAudioBridge.eqPresetCount) {
            val gains = NativeAudioBridge.eqPresetGains(preset)
            assertNotNull("第 $preset 组取不到", gains)
            assertEquals("第 $preset 组段数不对", bands, gains!!.size)
            gains.forEachIndexed { index, db ->
                assertTrue(
                    "第 $preset 组第 $index 段 $db dB 超出 ±12",
                    abs(db) <= 12.0f,
                )
            }
        }
    }

    @Test
    fun flatIsAllZeroAndOthersAreNot() {
        val flat = NativeAudioBridge.eqPresetGains(0)!!
        assertTrue("平坦组必须全 0，否则 A/B 基准失效", flat.all { it == 0.0f })

        for (preset in 1 until NativeAudioBridge.eqPresetCount) {
            val gains = NativeAudioBridge.eqPresetGains(preset)!!
            assertTrue("第 $preset 组全 0：等于换了没效果", gains.any { abs(it) > 0.4f })
        }
    }

    @Test
    fun presetsAreDistinctFromEachOther() {
        val tables = (0 until NativeAudioBridge.eqPresetCount)
            .map { NativeAudioBridge.eqPresetGains(it)!! }
        for (a in tables.indices) {
            for (b in a + 1 until tables.size) {
                assertTrue("第 $a 组与第 $b 组曲线完全一样", !tables[a].contentEquals(tables[b]))
            }
        }
    }

    @Test
    fun invalidPresetReturnsNullInsteadOfFakeFlat() {
        assertEquals(null, NativeAudioBridge.eqPresetGains(-1))
        assertEquals(null, NativeAudioBridge.eqPresetGains(NativeAudioBridge.eqPresetCount))
        assertEquals(null, NativeAudioBridge.eqPresetGains(99))
    }
}
