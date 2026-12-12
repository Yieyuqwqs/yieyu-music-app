package com.yieyu.core.nativebridge

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 10 组 31 段原生曲线的仪器测试（唯一真相在 `dsp/eq31_presets.h`）。
 *
 * 这里断言的都是"错了会静默失效"的地方：
 * 1. 组数 = 9，每组正好 31 段（少一个值，后面所有段全部错位，声音会怪但不会报错）
 * 2. 所有值在 ±12dB 内（超出这个范围的窄带容易啸叫）
 * 3. 平坦组全 0（它是 A/B 对比的基准）
 * 4. 除平坦外每组都真的不为 0，且两两不同（否则"换了没差别"）
 * 5. 非法组号返回 null，不能拿全 0 冒充一条真曲线
 */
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
