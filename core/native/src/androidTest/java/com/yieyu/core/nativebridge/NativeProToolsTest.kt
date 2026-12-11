package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 专业工具批仪器测试：8D / DJ 数学 / 调音器 YIN / 节拍器 /
 * 情绪曲线 / 相位分析，C++ 内核 + JNI 整条链。
 * 期望值来自主机数值验证（g++ 编译同一批头文件复算）：
 * 8D 0.5Hz 满强度右四分之一周期 R/L RMS 比 >1.3；
 * YIN 41.2–987.8Hz 误差 <1 音分量级；节拍器 120BPM 2 秒恰 4 拍。
 */
class NativeProToolsTest {

    private val sampleRate = 44_100

    private fun direct(shorts: ShortArray): ByteBuffer =
        ByteBuffer.allocateDirect(shorts.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            asShortBuffer().put(shorts)
        }

    @Test
    fun orbit8d_offIsByteIdentical_onOrbits() {
        val frames = sampleRate * 2
        val input = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val v = (0.6 * 32767 * sin(2 * PI * 440.0 * i / sampleRate)).toInt().toShort()
            input[i * 2] = v
            input[i * 2 + 1] = v
        }
        NativeOrbit8d(sampleRate, 2).use { orbit ->
            assertTrue("C 库没加载或创建失败", orbit.isReady)
            val inBuffer = direct(input)
            val outBuffer = direct(ShortArray(input.size))
            assertTrue(orbit.setParams(0.5f, 0f))
            assertEquals(frames, orbit.process(inBuffer, outBuffer, input.size))
            val out = ShortArray(input.size)
            outBuffer.position(0)
            outBuffer.asShortBuffer().get(out)
            assertArrayEquals("强度 0 必须逐字节直通", input, out)

            // 满强度 0.5Hz：一圈 2 秒，第二四分之一（0.25–0.5s）声源在右
            assertTrue(orbit.setParams(0.5f, 1f))
            val in2 = direct(input)
            val out2 = direct(ShortArray(input.size))
            orbit.process(in2, out2, input.size)
            val orbited = ShortArray(input.size)
            out2.position(0)
            out2.asShortBuffer().get(orbited)
            fun rms(fromFrame: Int, channel: Int): Double {
                var sum = 0.0
                val count = sampleRate / 4
                for (i in 0 until count) {
                    val v = orbited[(fromFrame + i) * 2 + channel] / 32768.0
                    sum += v * v
                }
                return sqrt(sum / count)
            }
            val rightQuarterL = rms(sampleRate / 4, 0)
            val rightQuarterR = rms(sampleRate / 4, 1)
            assertTrue(
                "声源在右时 R 应明显大于 L：L=${rightQuarterL} R=${rightQuarterR}",
                rightQuarterR > rightQuarterL * 1.3,
            )
            val leftQuarterL = rms(sampleRate + sampleRate / 4, 0)
            val leftQuarterR = rms(sampleRate + sampleRate / 4, 1)
            assertTrue(
                "声源在左时 L 应明显大于 R：L=${leftQuarterL} R=${leftQuarterR}",
                leftQuarterL > leftQuarterR * 1.3,
            )
        }
    }

    @Test
    fun djMix_equalPowerAndSync() {
        val mid = NativeDjMix.crossfadeGains(0f)
        assertEquals(0.7071f, mid.gainA, 0.001f)
        assertEquals(0.7071f, mid.gainB, 0.001f)
        val fullA = NativeDjMix.crossfadeGains(-1f)
        assertTrue(fullA.gainA > 0.999f && fullA.gainB < 0.001f)
        val sync = NativeDjMix.syncRatio(128f, 124f)
        assertNotNull(sync)
        assertTrue(sync!!.reachable)
        assertEquals(128f, sync.effectiveBpm, 0.05f)
        val far = NativeDjMix.syncRatio(140f, 100f)!!
        assertFalse("超程必须如实报不可达", far.reachable)
        assertEquals(1.08f, far.ratio, 0.0001f)
    }

    @Test
    fun tuner_yinAccurateAcrossRange() {
        for (hz in listOf(41.2f, 82.41f, 110f, 196f, 440f, 659.25f)) {
            val samples = FloatArray(4096) { i ->
                (0.5 * sin(2 * PI * hz * i / sampleRate) +
                    0.2 * sin(4 * PI * hz * i / sampleRate)).toFloat()
            }
            val pitch = NativeTuner.detect(samples, sampleRate)
            assertNotNull("调音器内核不可用", pitch)
            val cents = 1200 * kotlin.math.log2(pitch!!.hz / hz)
            assertTrue("$hz Hz 误差 $cents 音分过大", abs(cents) < 6f)
        }
        val silence = NativeTuner.detect(FloatArray(4096), sampleRate)
        assertEquals(0f, silence!!.hz, 0.001f)
    }

    @Test
    fun metronome_beatsAndAccent() {
        NativeMetronome(sampleRate, 1).use { metro ->
            assertTrue(metro.isReady)
            assertTrue(metro.setParams(120f, 4, 1, 0.8f))
            metro.start()
            val buffer = ShortArray(sampleRate * 2)
            assertEquals(sampleRate * 2, metro.render(buffer, sampleRate * 2))
            val beat = metro.beatState()
            assertNotNull(beat)
            assertEquals("120BPM 两秒恰 4 拍", 4L, beat!!.totalBeats)
            fun peak(from: Int): Int {
                var max = 0
                for (i in from until from + 2000) {
                    max = maxOf(max, abs(buffer[i].toInt()))
                }
                return max
            }
            assertTrue("重音应比普通拍响", peak(0) > peak(sampleRate / 2) * 1.2)
            // 拍间应静音
            var between = 0
            for (i in sampleRate / 4 until sampleRate / 4 + 1000) {
                between += abs(buffer[i].toInt())
            }
            assertEquals(0, between)
        }
    }

    @Test
    fun emotionCurve_findsClimax() {
        val count = 24
        val valence = FloatArray(count) { -0.4f }
        val arousal = FloatArray(count) { 0.3f }
        val energy = FloatArray(count) { 0.3f }
        for (i in 14..18) {
            valence[i] = 0.6f
            arousal[i] = 0.95f
            energy[i] = 0.95f
        }
        val curve = NativeEmotionCurve.compute(valence, arousal, energy, 128f)
        assertNotNull("情绪内核不可用", curve)
        assertEquals(1, curve!!.climaxes.size)
        assertTrue(curve.climaxes[0].peakSegment in 14..18)
        assertEquals(1f, curve.energyCoverage, 0.01f)
        assertTrue(curve.intensity[16] > curve.intensity[2] + 0.3f)
    }

    @Test
    fun analyzerSession_phaseStats() {
        NativeAudioSession(sampleRate, 2, 1024, 64).use { session ->
            assertTrue(session.isReady)
            val frames = sampleRate
            val input = ShortArray(frames * 2)
            for (i in 0 until frames) {
                val v = (0.5 * 32767 * sin(2 * PI * 440.0 * i / sampleRate))
                    .toInt().toShort()
                input[i * 2] = v
                input[i * 2 + 1] = v
            }
            val inBuffer = direct(input)
            val outBuffer = direct(ShortArray(input.size))
            assertTrue(
                session.feedBlock(
                    input = inBuffer,
                    inputOffset = 0,
                    lengthBytes = input.size * 2,
                    output = outBuffer,
                    outputOffset = 0,
                    gain = 1f,
                    applyGain = false,
                ),
            )
            val snapshot = session.analyzeStereo()
            assertNotNull("相位快照应有数据", snapshot)
            assertTrue("单声道相关应≈1：${snapshot!!.correlation}",
                snapshot.correlation > 0.99f)
            assertEquals(-9.0f, snapshot.rmsLDb, 0.3f)
            assertTrue(snapshot.valid)
            assertTrue(snapshot.points > 0)
            // 8D 下发到会话
            assertTrue(session.setOrbit8d(true, 0.08f, 0.8f))
            assertTrue(session.setOrbit8d(false, 0.08f, 0.8f))
        }
    }
}
