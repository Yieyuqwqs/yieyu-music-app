package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 环绕声的仪器测试（C++ 内核 + C ABI + JNI 整条链）。
 *
 * 四条底线，错了在真机上就是"开了没效果"或"开到最大破音"：
 * 1. mode=0 必须逐字节直通（关掉还在染色就是 bug）
 * 2. 声场模式对"左右不同的信号"必须真的改变输出
 * 3. 单声道素材必须旁路（没有声道差，硬加宽只会变成相位怪声）
 * 4. 满刻度输入下输出不得越界（越界就是爆音）
 */
class NativeSurroundTest {

    private val sampleRate = 44_100

    /** 左右不同的立体声：左 440Hz，右 660Hz —— 有声道差才能测加宽 */
    private fun stereoPair(frames: Int, amplitude: Double = 12000.0): ByteArray {
        val shorts = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val left = (Math.sin(2.0 * Math.PI * 440.0 * i / sampleRate) * amplitude).toInt().toShort()
            val right = (Math.sin(2.0 * Math.PI * 660.0 * i / sampleRate) * amplitude).toInt().toShort()
            shorts[i * 2] = left
            shorts[i * 2 + 1] = right
        }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return bytes
    }

    private fun direct(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            flip()
        }

    private fun run(
        session: NativeAudioSession,
        bytes: ByteArray,
        configure: (NativeAudioSession) -> Unit,
    ): ByteArray {
        configure(session)
        val output = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN)
        session.feed(direct(bytes), 0, bytes.size, output, 0, 1f, false)
        val result = ByteArray(bytes.size)
        output.position(0)
        output.get(result)
        return result
    }

    @Test
    fun modeOff_isByteIdentical() {
        NativeAudioSession(sampleRate, 2).use { session ->
            assertTrue("会话没就绪", session.isReady)
            val input = stereoPair(1024)
            val output = run(session, input) { it.setSurround(mode = 0, amount = 1f, speedHz = 0.1f) }
            assertArrayEquals("关闭环绕必须逐字节直通", input, output)
            assertEquals("关闭时模式应为 0", 0, session.surroundMode)
        }
    }

    @Test
    fun wideMode_changesStereoImage() {
        NativeAudioSession(sampleRate, 2).use { session ->
            val input = stereoPair(2048)
            val output = run(session, input) { it.setSurround(mode = 1, amount = 1f, speedHz = 0.1f) }
            assertTrue("声场模式没有改变输出，说明没接上", !input.contentEquals(output))
            assertEquals("模式应已生效", 1, session.surroundMode)
        }
    }

    @Test
    fun monoInput_isBypassed() {
        NativeAudioSession(sampleRate, 1).use { session ->
            val frames = 1024
            val shorts = ShortArray(frames) { i ->
                (Math.sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 12000.0).toInt().toShort()
            }
            val bytes = ByteArray(shorts.size * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)

            val output = run(session, bytes) { it.setSurround(mode = 1, amount = 1f, speedHz = 0.1f) }
            assertArrayEquals("单声道必须旁路（否则会变相位怪声）", bytes, output)
        }
    }

    @Test
    fun silenceIn_staysSilentInEveryMode() {
        // 环绕内核里没有任何反馈回路，静音进去必须静音出来。
        // 这条专门防"自激/直流泄漏"——那会表现为底噪变大、电流声。
        NativeAudioSession(sampleRate, 2).use { session ->
            val frames = 4096
            val silence = ByteArray(frames * 2 * 2)
            for (mode in 1..3) {
                val output = ByteBuffer.allocateDirect(silence.size).order(ByteOrder.LITTLE_ENDIAN)
                session.setSurround(mode, 1f, 0.3f)
                session.feed(direct(silence), 0, silence.size, output, 0, 1f, false)
                val result = ByteArray(silence.size)
                output.position(0)
                output.get(result)
                val check = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var peak = 0
                while (check.hasRemaining()) peak = maxOf(peak, abs(check.get().toInt()))
                assertEquals("模式 $mode 下静音输入产生了输出（自激/直流泄漏）", 0, peak)
            }
        }
    }

    @Test
    fun output_staysInRangeAtFullScale() {

        NativeAudioSession(sampleRate, 2).use { session ->
            val frames = 1024
            // 同相满刻度方波。原来写成逐样本交替 = 左右反相，
            // 立体声处理里"反相"等于纯侧声道，测试就没在测正常素材了（规则 23）。
            val shorts = ShortArray(frames * 2) { if ((it / 2) % 2 == 0) 32767 else -32768 }

            val bytes = ByteArray(shorts.size * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)

            // 三种模式各跑一遍，都不能出界
            for (mode in 1..3) {
                val output = run(session, bytes) { it.setSurround(mode, 1f, 0.3f) }
                val check = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var peak = 0
                while (check.hasRemaining()) {
                    val value = abs(check.get().toInt())
                    if (value > peak) peak = value
                }
                assertTrue("模式 $mode 输出越界（会爆音）：峰值 $peak", peak <= 32767)
            }
        }
    }
}
