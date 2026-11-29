package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 31 段均衡器的仪器测试。
 *
 * 验证的是 C++ 内核 + C ABI + 交错/平面转换这一整条链路，纯 JVM 测不到。
 * 重点不在"滤波器公式对不对"（那是内核作者已经调过的），
 * 而在：**旁路是否真的一个样本都不改**、**增益是否真的生效**、**跨块状态是否连续**。
 */
class NativeEq31Test {

    private val sampleRate = 44_100
    private val channels = 2

    private fun directBuffer(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            flip()
        }

    private fun toneBytes(frames: Int, freq: Double, amplitude: Double = 12000.0): ByteArray {
        val shorts = ShortArray(frames * channels)
        for (frame in 0 until frames) {
            val value = (Math.sin(2.0 * Math.PI * freq * frame / sampleRate) * amplitude).toInt().toShort()
            for (channel in 0 until channels) shorts[frame * channels + channel] = value
        }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return bytes
    }

    private fun rms(bytes: ByteArray, fromSample: Int = 0): Double {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var sum = 0.0
        var count = 0
        while (buffer.hasRemaining()) {
            val value = buffer.get().toDouble() / 32768.0
            sum += value * value
            count++
        }
        return if (count == 0) 0.0 else sqrt(sum / count)
    }

    @Test
    fun sessionIsReady() {
        val eq = NativeEq31(sampleRate, channels)
        assertTrue("均衡器会话创建失败", eq.isReady)
        eq.close()
    }

    @Test
    fun bypassIsByteIdentical() {
        val eq = NativeEq31(sampleRate, channels)
        try {
            eq.setBands(31)
            eq.setEnabled(false)
            val input = toneBytes(1024, 1000.0)
            val outBuffer = directBuffer(ByteArray(input.size))
            val frames = eq.process(directBuffer(input), outBuffer, input.size)
            assertEquals(1024, frames)
            outBuffer.position(0)
            val output = ByteArray(input.size)
            outBuffer.get(output)
            assertTrue("EQ 关闭时必须逐字节透传", input.contentEquals(output))
        } finally {
            eq.close()
        }
    }

    @Test
    fun boostAtOneKilohertz_raisesThatTone() {
        val eq = NativeEq31(sampleRate, channels)
        try {
            // 31 段频点里 1000Hz 是第 18 段（index 17）
            val gains = FloatArray(31)
            gains[17] = 12f
            eq.setGains31(gains)
            eq.setBands(31)
            eq.setEnabled(true)
            eq.setHeadroom(false)

            val input = toneBytes(1024, 1000.0)
            val inputLevel = rms(input)
            var lastOutput = ByteArray(0)
            // 参数有约 30ms 平滑，多喂几块再测最后一块
            repeat(8) {
                val outBuffer = directBuffer(ByteArray(input.size))
                eq.process(directBuffer(input), outBuffer, input.size)
                outBuffer.position(0)
                lastOutput = ByteArray(input.size)
                outBuffer.get(lastOutput)
            }
            val outputLevel = rms(lastOutput)
            assertTrue(
                "+12dB 之后 1kHz 应该明显更响：in=$inputLevel out=$outputLevel",
                outputLevel > inputLevel * 2.0,
            )
        } finally {
            eq.close()
        }
    }

    @Test
    fun boostAtOneKilohertz_leavesLowToneMostlyAlone() {
        val eq = NativeEq31(sampleRate, channels)
        try {
            val gains = FloatArray(31)
            gains[17] = 12f
            eq.setGains31(gains)
            eq.setBands(31)
            eq.setEnabled(true)
            eq.setHeadroom(false)

            val input = toneBytes(1024, 80.0)
            val inputLevel = rms(input)
            var lastOutput = ByteArray(0)
            repeat(8) {
                val outBuffer = directBuffer(ByteArray(input.size))
                eq.process(directBuffer(input), outBuffer, input.size)
                outBuffer.position(0)
                lastOutput = ByteArray(input.size)
                outBuffer.get(lastOutput)
            }
            val outputLevel = rms(lastOutput)
            // 1/3 倍频程 peaking 在 80Hz 处不该被 1kHz 段抬起
            assertTrue(
                "80Hz 不该被 1kHz 的增益抬起：in=$inputLevel out=$outputLevel",
                outputLevel < inputLevel * 1.3,
            )
        } finally {
            eq.close()
        }
    }

    @Test
    fun blockContinuity_singleCallMatchesSplitCalls() {
        val gains = FloatArray(31)
        gains[17] = 6f

        val whole = NativeEq31(sampleRate, channels)
        val split = NativeEq31(sampleRate, channels)
        try {
            listOf(whole, split).forEach {
                it.setGains31(gains)
                it.setBands(31)
                it.setEnabled(true)
                it.setHeadroom(false)
            }

            val input = toneBytes(2048, 1000.0)

            val wholeOut = directBuffer(ByteArray(input.size))
            whole.process(directBuffer(input), wholeOut, input.size)

            val splitBuffer = directBuffer(ByteArray(input.size))
            val halfBytes = input.size / 2
            val first = input.copyOfRange(0, halfBytes)
            val second = input.copyOfRange(halfBytes, input.size)
            // 前半块：直接写进整体缓冲的 [0, halfBytes)
            splitBuffer.position(0)
            splitBuffer.limit(halfBytes)
            val firstOut = splitBuffer.slice().order(ByteOrder.LITTLE_ENDIAN)
            split.process(directBuffer(first), firstOut, halfBytes)
            // 后半块：写进 [halfBytes, size)
            splitBuffer.position(halfBytes)
            splitBuffer.limit(input.size)
            val secondOut = splitBuffer.slice().order(ByteOrder.LITTLE_ENDIAN)
            split.process(directBuffer(second), secondOut, halfBytes)
            splitBuffer.limit(input.size)

            wholeOut.position(0)
            val wholeBytes = ByteArray(input.size)
            wholeOut.get(wholeBytes)
            splitBuffer.position(0)
            val splitBytes = ByteArray(input.size)
            splitBuffer.get(splitBytes)

            // 滤波器有状态：分两次处理与一次处理必须一致（允许极小的取整误差）
            val wholeShorts = ByteBuffer.wrap(wholeBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val splitShorts = ByteBuffer.wrap(splitBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var maxDiff = 0
            for (index in 0 until wholeShorts.capacity()) {
                val diff = Math.abs(wholeShorts.get(index).toInt() - splitShorts.get(index).toInt())
                if (diff > maxDiff) maxDiff = diff
            }
            assertTrue("跨块状态不一致，最大差值 $maxDiff", maxDiff <= 2)
        } finally {
            whole.close()
            split.close()
        }
    }

    @Test
    fun closedSession_returnsZero() {
        val eq = NativeEq31(sampleRate, channels)
        eq.close()
        val input = toneBytes(64, 1000.0)
        assertEquals(0, eq.process(directBuffer(input), directBuffer(ByteArray(input.size)), input.size))
    }
}
