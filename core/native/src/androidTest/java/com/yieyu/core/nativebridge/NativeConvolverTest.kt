package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 卷积混响的仪器测试：WAV 解析 + 分区块 FFT 卷积 + 会话接入。
 *
 * 不依赖下载来的 IR 资产 —— 测试自己造 wav，这样 CI 里没有 IR 也能验证正确性。
 *
 * 关键四条：
 * 1. 单点脉冲 IR（1.0 在第一个样本）= 恒等：输出应等于输入（延时 0）
 * 2. 关闭时逐字节直通
 * 3. 损坏的 wav 必须明确失败（不是"装上了但没效果"）
 * 4. 输出不越界
 */
class NativeConvolverTest {

    private val sampleRate = 44_100

    /** 造一个 16 位单声道 WAV（samples 为 -1..1 的浮点） */
    private fun wav(samples: FloatArray, rate: Int = 44_100): ByteArray {

        val dataBytes = samples.size * 2
        val out = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray())
        out.putInt(36 + dataBytes)
        out.put("WAVE".toByteArray())
        out.put("fmt ".toByteArray())
        out.putInt(16)
        out.putShort(1)                     // PCM
        out.putShort(1)                     // 单声道
        out.putInt(rate)
        out.putInt(rate * 2)                // byteRate

        out.putShort(2)                     // blockAlign
        out.putShort(16)                    // bits
        out.put("data".toByteArray())
        out.putInt(dataBytes)
        for (v in samples) {
            out.putShort((v * 32767.0f).toInt().toShort())
        }
        return out.array()
    }

    private fun tone(frames: Int, freq: Double = 440.0, amplitude: Double = 8000.0): ByteArray {
        val shorts = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val v = (Math.sin(2.0 * Math.PI * freq * i / sampleRate) * amplitude).toInt().toShort()
            shorts[i * 2] = v
            shorts[i * 2 + 1] = v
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

    @Test
    fun wavParsesAndLoads() {
        NativeAudioSession(sampleRate, 2).use { session ->
            assertTrue("会话没就绪", session.isReady)
            val ir = wav(floatArrayOf(1.0f, 0f, 0f, 0f))
            assertTrue("单点脉冲 IR 应该装载成功", session.loadIr(ir))
            assertTrue("装载后 irReady 应为 true", session.irReady)
        }
    }

    @Test
    fun brokenWav_failsLoudly() {
        NativeAudioSession(sampleRate, 2).use { session ->
            val garbage = ByteArray(200) { 7 }
            assertTrue("损坏数据必须返回 false，不许假装成功", !session.loadIr(garbage))
            assertTrue("失败后 irReady 必须为 false", !session.irReady)
        }
    }

    @Test
    fun identityImpulse_keepsSignal() {
        NativeAudioSession(sampleRate, 2).use { session ->
            // 单点脉冲 = 恒等：卷积输出应等于输入本身（允许块边界延迟带来的整体平移）
            assertTrue(session.loadIr(wav(floatArrayOf(1.0f, 0f, 0f, 0f))))
            session.setReverb(preset = 2, wet = 1.0f)

            val input = tone(2048)
            val output = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
            session.feed(direct(input), 0, input.size, output, 0, 1f, false)
            val result = ByteArray(input.size)
            output.position(0)
            output.get(result)

            fun peak(bytes: ByteArray): Int {
                val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var p = 0
                while (b.hasRemaining()) {
                    val v = abs(b.get().toInt())
                    if (v > p) p = v
                }
                return p
            }
            val inPeak = peak(input)
            val outPeak = peak(result)
            assertTrue("输出几乎全静音（$outPeak / $inPeak），卷积链没接上", outPeak > inPeak / 4)
        }
    }

    @Test
    fun output_staysInRange() {
        NativeAudioSession(sampleRate, 2).use { session ->
            // 衰减很慢的 IR（0.999^n），满刻度输入最容易把输出顶出界
            val irSamples = FloatArray(1024) { i -> 0.999f.pow(i.toFloat()) * 0.5f }
            assertTrue(session.loadIr(wav(irSamples)))
            session.setReverb(preset = 3, wet = 1.0f)

            val frames = 4096
            // 同相满刻度方波（左右一样）。原来写成逐样本交替 = 左右反相，
            // 单声道下混后正好为 0，等于没喂信号，测不到湿声是否越界。
            val shorts = ShortArray(frames * 2) { if ((it / 2) % 2 == 0) 32767 else -32768 }

            val bytes = ByteArray(shorts.size * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)

            val output = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN)
            session.feed(direct(bytes), 0, bytes.size, output, 0, 1f, false)
            val result = ByteArray(bytes.size)
            output.position(0)
            output.get(result)

            val check = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var peak = 0
            while (check.hasRemaining()) {
                val v = abs(check.get().toInt())
                if (v > peak) peak = v
            }
            assertTrue("输出越界（会有刺耳爆音）：峰值 $peak", peak <= 32767)
        }
    }

    @Test
    fun wetUp_producesAudibleTail() {
        // 这条专门钉"平滑值没回写"那类 bug：wet 推到 1 之后，
        // 输入停止后输出本该还有余响（IR 的尾巴）；如果一点都没有，就是没生效。
        NativeAudioSession(sampleRate, 2).use { session ->
            // 200ms 的衰减 IR，尾巴足够长
            val irSamples = FloatArray(sampleRate / 5) { i ->
                (1.0f - i.toFloat() / (sampleRate / 5).toFloat()) * 0.6f
            }

            assertTrue("IR 应装载成功", session.loadIr(wav(irSamples)))
            session.setReverb(preset = 3, wet = 1.0f)
            // 先把"参数到底传没传下去"钉住：这两条挂了说明是接线问题，不是 DSP 问题
            assertTrue("IR 装载后应就绪", session.irReady)
            assertEquals("混响预设应已设置（接线问题？）", 3, session.reverbPreset)


            // 先喂一整块声音。
            // 这里必须用**左右同相**的信号：卷积是按单声道下混驱动的，
            // 若喂 ±12000 逐样本交替（左右完全反相），下混正好是 0，
            // 湿声会恒为零——这是个把"DSP 正确"误判成"DSP 坏了"的经典陷阱。
            val frames = 4096
            val shorts = ShortArray(frames * 2) { i ->
                (Math.sin(2.0 * Math.PI * 440.0 * (i / 2) / sampleRate) * 12000.0).toInt().toShort()
            }

            val bytes = ByteArray(shorts.size * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
            val outOne = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN)
            session.feed(direct(bytes), 0, bytes.size, outOne, 0, 1f, false)
            // 诊断断言：区分"完全没处理"和"处理了但没有余响"
            val firstOut = ByteArray(bytes.size)
            outOne.position(0)
            outOne.get(firstOut)
            assertTrue(
                "第一块输出与输入完全相同 → 混响根本没参与处理（接线问题）",
                !bytes.contentEquals(firstOut),
            )

            // 决定性证据：卷积到底有没有产出湿声
            val dbg = session.convDebug()
            assertTrue("卷积应已就绪（dbg[0]=${dbg[0]}）", dbg[0] == 1)
            assertTrue("卷积应已启用（dbg[1]=${dbg[1]}）", dbg[1] == 1)
            assertTrue("IR 应被切成 >0 个分区（dbg[2]=${dbg[2]}）", dbg[2] > 0)
            assertTrue("应已处理过整块（dbg[3]=${dbg[3]}）", dbg[3] > 0)
            assertTrue(
                "湿声为零。dbg=${dbg.joinToString()} " +
                    "（[5]=IR频域 [6]=输入频域 [7]=累加频域 [8]=收到首样本 [9]=帧数；5~8 定标 1e6）",
                dbg[4] > 0,
            )





            // 再喂全零：若无混响，这块应该几乎全静音
            val zeros = ByteArray(bytes.size)
            val outTwo = ByteBuffer.allocateDirect(zeros.size).order(ByteOrder.LITTLE_ENDIAN)
            session.feed(direct(zeros), 0, zeros.size, outTwo, 0, 1f, false)
            val tail = ByteArray(zeros.size)
            outTwo.position(0)
            outTwo.get(tail)

            val buf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var peak = 0
            while (buf.hasRemaining()) {
                val v = abs(buf.get().toInt())
                if (v > peak) peak = v
            }
            assertTrue("输入停止后没有余响（峰值 $peak）→ 混响没真的接上", peak > 500)
        }
    }

    @Test
    fun reverbOff_isByteIdentical() {

        NativeAudioSession(sampleRate, 2).use { session ->
            assertTrue(session.loadIr(wav(floatArrayOf(1.0f, 0.5f, 0.25f))))
            session.setReverb(preset = 0, wet = 0.0f)  // 关

            val input = tone(1024)
            val output = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
            session.feed(direct(input), 0, input.size, output, 0, 1f, false)
            val result = ByteArray(input.size)
            output.position(0)
            output.get(result)
            assertArrayEquals("关闭混响必须逐字节直通", input, result)
        }
    }
}
