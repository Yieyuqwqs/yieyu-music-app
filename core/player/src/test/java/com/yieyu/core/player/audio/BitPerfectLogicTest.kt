package com.yieyu.core.player.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * USB DAC 直通判定单测：钉住「如实标注」口径——
 * 无设备不旁路、能力内才说直通、不在能力内明说重采样、
 * 未报告能力不猜、DoP 前提缺一不可。
 */
class BitPerfectLogicTest {

    private val dac = UsbDacCapability(
        deviceId = 7,
        name = "Test DAC",
        sampleRates = listOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000),
        channelCounts = listOf(2),
        pcmBitDepths = listOf(16, 24, 32),
        usbIdText = "1234:5678",
    )

    @Test
    fun off_neverBypasses() {
        val decision = BitPerfectLogic.decide(
            enabled = false,
            device = dac,
            output = OutputFormat(44_100, 16, 2),
        )
        assertEquals(BitPerfectStatus.OFF, decision.status)
        assertFalse(decision.effectsBypassed)
        assertFalse(decision.routeToDevice)
    }

    @Test
    fun enabledWithoutDevice_doesNotBypassOrPretend() {
        val decision = BitPerfectLogic.decide(
            enabled = true,
            device = null,
            output = OutputFormat(44_100, 16, 2),
        )
        assertEquals(BitPerfectStatus.NO_DEVICE, decision.status)
        assertFalse("无 DAC 时不许旁路音效", decision.effectsBypassed)
        assertTrue(decision.headline.contains("未检测到"))
        assertTrue(decision.detail.contains("不会假装"))
    }

    @Test
    fun enabledWithDeviceBeforePlayback_waitsForFormat() {
        val decision = BitPerfectLogic.decide(true, dac, output = null)
        assertEquals(BitPerfectStatus.WAITING_FORMAT, decision.status)
        assertTrue(decision.effectsBypassed)
        assertTrue(decision.routeToDevice)
    }

    @Test
    fun rateInCapability_isDirectButNotExclusive() {
        val decision = BitPerfectLogic.decide(
            enabled = true,
            device = dac,
            output = OutputFormat(96_000, 24, 2),
        )
        assertEquals(BitPerfectStatus.DIRECT, decision.status)
        assertTrue(decision.effectsBypassed)
        // 文案必须带边界：系统混音直通 ≠ 硬件独占
        assertTrue(decision.headline.contains("系统混音直通"))
        assertTrue(decision.detail.contains("不是硬件独占"))
    }

    @Test
    fun rateOutsideCapability_saysResampleWithReason() {
        val limited = dac.copy(sampleRates = listOf(44_100, 48_000))
        val decision = BitPerfectLogic.decide(
            enabled = true,
            device = limited,
            output = OutputFormat(96_000, 24, 2),
        )
        assertEquals(BitPerfectStatus.WILL_RESAMPLE, decision.status)
        assertEquals(48_000, decision.resampleTargetRate)
        assertTrue(decision.headline.contains("重采样"))
        assertTrue(decision.detail.contains("不是 bit-perfect"))
    }

    @Test
    fun unreportedCapability_admitsUnknown() {
        val silent = dac.copy(sampleRates = emptyList())
        val decision = BitPerfectLogic.decide(
            enabled = true,
            device = silent,
            output = OutputFormat(44_100, 16, 2),
        )
        assertEquals(BitPerfectStatus.UNKNOWN_CAPABILITY, decision.status)
        assertTrue(decision.detail.contains("无法确认"))
    }

    @Test
    fun nearestRate_prefersNotBelowSource() {
        val supported = listOf(44_100, 48_000, 96_000)
        assertEquals(48_000, BitPerfectLogic.nearestRate(supported, 47_000))
        assertEquals(96_000, BitPerfectLogic.nearestRate(supported, 200_000))
        assertEquals(44_100, BitPerfectLogic.nearestRate(supported, 44_100))
    }

    @Test
    fun dop_requiresAllPreconditions() {
        // 直通没生效
        assertFalse(
            BitPerfectLogic.dopAvailability(false, dac, 176_400, 34).first,
        )
        // 系统太旧
        assertFalse(
            BitPerfectLogic.dopAvailability(true, dac, 176_400, 30).first,
        )
        // DAC 未报告 24bit
        assertFalse(
            BitPerfectLogic.dopAvailability(
                true, dac.copy(pcmBitDepths = listOf(16)), 176_400, 34,
            ).first,
        )
        // 载波率不在报告能力内
        assertFalse(
            BitPerfectLogic.dopAvailability(true, dac, 352_800, 34).first,
        )
        // 全满足
        val (available, detail) =
            BitPerfectLogic.dopAvailability(true, dac, 176_400, 34)
        assertTrue(available)
        assertTrue(detail.contains("先把音量调低"))
    }

    @Test
    fun capabilityLabel_onlyReportsKnownValues() {
        val label = BitPerfectLogic.capabilityLabel(dac)
        assertTrue(label.contains("44.1kHz"))
        assertTrue(label.contains("192kHz"))
        assertTrue(label.contains("24bit"))
        val unknown = BitPerfectLogic.capabilityLabel(
            dac.copy(sampleRates = emptyList(), pcmBitDepths = emptyList()),
        )
        assertTrue(unknown.contains("未报告"))
    }

    @Test
    fun pickBest_prefersDacOverHeadsetThenCapability() {
        val headset = dac.copy(deviceId = 1, isHeadset = true)
        val weakDac = dac.copy(deviceId = 2, sampleRates = listOf(48_000))
        val strongDac = dac.copy(deviceId = 3)
        val (picked, _) = UsbDacMonitor.pickBest(
            listOf(headset to "h", weakDac to "w", strongDac to "s"),
        )
        assertEquals(3, picked?.deviceId)
        val (none, _) = UsbDacMonitor.pickBest(emptyList<Pair<UsbDacCapability, String>>())
        assertEquals(null, none)
    }

    @Test
    fun state_aggregatesDecisionAndDop() {
        val state = BitPerfectLogic.state(
            enabled = true,
            dopEnabled = true,
            device = dac,
            output = OutputFormat(176_400, 24, 2),
            dopCarrierRate = 176_400,
            sdkInt = 34,
        )
        assertTrue(state.active)
        assertTrue(state.effectsBypassed)
        assertTrue(state.dopAvailable)
        assertEquals("176.4kHz · 24bit · 立体声", state.outputFormatLabel)
    }
}
