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
    private fun wav(samples: FloatArray, rate: Int = 44_100): ByteArray = wavPcm(samples, channels = 1, rate = rate)

    /** 造多声道 WAV：samples 已按帧交错 */
    private fun wavPcm(samples: FloatArray, channels: Int, rate: Int): ByteArray {

        val dataBytes = samples.size * 2
        val out = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)

        out.put("RIFF".toByteArray())
        out.putInt(36 + dataBytes)
        out.put("WAVE".toByteArray())
        out.put("fmt ".toByteArray())
        out.putInt(16)
        out.putShort(1)                     // PCM
        out.putShort(channels.toShort())    // 声道数
        out.putInt(rate)
        out.putInt(rate * 2 * channels)     // byteRate

        out.putShort((2 * channels).toShort())  // blockAlign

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
            // 单点脉冲只有 1 个样本的能量，按 -58dBFS 参考归一化后本来就该**明显小于**原声，
            // 所以这里只钉"链子通没通"（非零且不超过原声），响度校准由
            // denseIrLoudness_matchesInput 那条测。历史上这条断言写的是 > inPeak/4，
            // 那是按旧的 0.1/rms 归一化写的，正是"响 23dB"的元凶。
            assertTrue("卷积输出为零（$outPeak）→ 链子没通", outPeak > 0)
            assertTrue("单点脉冲不该比原声更响（$outPeak / $inPeak）", outPeak <= inPeak)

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

    /** 确定性伪随机：测试之间不能有随机差异，否则回归无意义 */
    private fun noise(count: Int, seed: Long = 12345L): FloatArray {
        var state = seed
        return FloatArray(count) {
            state = state * 6364136223846793005L + 1442695040888963407L
            val v = ((state ushr 33).toInt() % 2001) - 1000
            v / 1000.0f
        }
    }

    @Test
    fun denseIrLoudness_matchesInput() {
        // 这条钉"归一化量级"：真实房间 IR 的能量是密的，
        // 装进去之后湿声整体响度应当和原声同一量级（老项目 -58dBFS 参考 + 240% 效果音量）。
        // 历史 bug：旧归一化 0.1/rms 让湿声比原声**响 23dB**，听感是糊了一层白噪。
        NativeAudioSession(sampleRate, 2).use { session ->
            // 1 秒指数衰减的噪声 IR（模拟真实房间）。噪声先算好，别在循环里重复生成
            val frames = sampleRate
            val source = noise(frames)
            val ir = FloatArray(frames) { i ->
                val decay = Math.exp(-3.0 * i / frames).toFloat()
                source[i] * decay * 0.5f
            }

            assertTrue("真实形状的 IR 应装载成功", session.loadIr(wav(ir)))
            session.setReverb(preset = 3, wet = 1.0f)

            val input = tone(8192, freq = 220.0, amplitude = 6000.0)
            val output = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
            session.feed(direct(input), 0, input.size, output, 0, 1f, false)
            val result = ByteArray(input.size)
            output.position(0)
            output.get(result)

            fun rms(bytes: ByteArray): Double {
                val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var sum = 0.0
                var n = 0
                while (b.hasRemaining()) {
                    val v = b.get().toDouble() / 32768.0
                    sum += v * v
                    n++
                }
                return Math.sqrt(sum / n)
            }
            val ratio = rms(result) / rms(input)
            assertTrue("湿声/原声 = $ratio，超出 0.1~3 的合理区间（归一化又跑偏了）", ratio > 0.1 && ratio < 3.0)
        }
    }

    @Test
    fun fourChannelIr_loadsAsTrueStereo() {
        // 4 声道 = 真立体声矩阵：[LL, LR, RL, RR]
        // 这条钉两件事：① 4 声道不再被 load_ir 拒绝；② 左右确实走了不同核，不是同一份东西。
        NativeAudioSession(sampleRate, 2).use { session ->
            val frames = 4096
            val ir = FloatArray(frames * 4)
            for (i in 0 until frames) {
                ir[i * 4 + 0] = if (i == 0) 1.0f else 0f            // LL：直达
                ir[i * 4 + 1] = if (i == 64) 0.5f else 0f           // LR：跨到右耳
                ir[i * 4 + 2] = 0f                                  // RL：不给（左右必然不同）
                ir[i * 4 + 3] = if (i == 0) 1.0f else 0f            // RR：直达
            }
            assertTrue("4 声道 IR 必须能装载（历史 bug：直接拒绝→静默回退算法混响）", session.loadIr(wavPcm(ir, channels = 4, rate = sampleRate)))
            session.setReverb(preset = 3, wet = 1.0f)
            assertTrue("4 声道 IR 装载后应就绪", session.irReady)
            val dbg = session.convDebug()
            assertTrue("应有分区（dbg=${dbg.joinToString()}）", dbg[2] > 0)

            val input = tone(4096)
            val output = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
            session.feed(direct(input), 0, input.size, output, 0, 1f, false)
            val result = ByteArray(input.size)
            output.position(0)
            output.get(result)

            val b = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var diff = 0L
            var energy = 0L
            while (b.hasRemaining()) {
                val l = b.get().toInt()
                val r = if (b.hasRemaining()) b.get().toInt() else 0
                diff += abs(l - r).toLong()
                energy += (abs(l) + abs(r)).toLong()
            }
            assertTrue("左右输出完全一致 → 4 声道被当成单声道用了", diff > 0)
            assertTrue("输出全静音（energy=$energy）", energy > 0)
        }
    }

@Test
    fun roomSwitch_crossfadesInsteadOfCutting() {
        /*
         * 这条钉的是用户报的"来回切换它有噪音"：
         * 以前换房间 = 新 IR 装到同一个内核里 + wet_now 直接归零，
         * 旧房间的尾巴从满音量瞬间消失，听感是一声"咔"。
         * 现在的契约：换房间时两个内核并行 150ms 余弦交叉淡化，
         * 因此
         *   1. 输出里不能出现"台阶"（相邻样本差不能突然比切换前大很多）
         *   2. 切换过程中不能掉到静音（干声与湿声都不该有空洞）
         */
        NativeAudioSession(sampleRate, 2).use { session ->
            fun irA(): ByteArray = wav(
                FloatArray(2048) { i -> (Math.exp(-6.0 * i / 2048) * 0.5).toFloat() },
            )

            fun irB(): ByteArray = wav(
                FloatArray(4096) { i -> (Math.exp(-2.0 * i / 4096) * 0.5).toFloat() },
            )

            fun maxStep(bytes: ByteArray, previousTail: Int): Pair<Int, Int> {
                val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var step = 0
                var last = previousTail
                var peak = 0
                while (b.hasRemaining()) {
                    val v = b.get().toInt()
                    val d = abs(v - last)
                    if (d > step) step = d
                    if (abs(v) > peak) peak = abs(v)
                    last = v
                }
                return step to last
            }

            assertTrue(session.loadIr(irA()))
            session.setReverb(preset = 3, wet = 1.0f)

            val block = 1024
            val input = tone(block)
            var baselineStep = 0
            var lastSample = 0

            fun render(): ByteArray {
                val out = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
                session.feed(direct(input), 0, input.size, out, 0, 1f, false)
                val result = ByteArray(input.size)
                out.position(0)
                out.get(result)
                return result
            }

            // 先让旧房间跑稳，取"正常时的最大台阶"作为基线
            repeat(6) {
                val (step, last) = maxStep(render(), lastSample)
                baselineStep = maxOf(baselineStep, step)
                lastSample = last
            }
            assertTrue("基线台阶异常（$baselineStep）→ 先修好稳态再谈切换", baselineStep > 0)

            // 换房间：这一块之前装载，之后继续出 8 块
            assertTrue("换房间的 IR 必须装载成功", session.loadIr(irB()))

            var switchStep = 0
            var sum = 0.0
            var count = 0
            repeat(8) {
                val bytes = render()
                val (step, last) = maxStep(bytes, lastSample)
                switchStep = maxOf(switchStep, step)
                lastSample = last
                val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                while (b.hasRemaining()) {
                    val v = b.get().toDouble()
                    sum += v * v
                    count++
                }
            }

            // 1) 不许有"台阶"：旧实现是瞬间切断尾巴，台阶会是基线的数倍到数十倍
            assertTrue(
                "换房间出现台阶（切换 $switchStep vs 基线 $baselineStep）→ 又变成硬切了",
                switchStep <= baselineStep * 3 + 2000,
            )
            // 2) 不许有空洞：切换窗口内整体能量必须还在
            val rms = if (count == 0) 0.0 else Math.sqrt(sum / count)
            assertTrue("换房间时掉到静音（rms=$rms）→ 有干声空洞", rms > 100.0)
            assertTrue("换完房间应该还就绪", session.irReady)
        }
    }

@Test
    fun turningReverbOff_fadesInsteadOfCutting() {
        /*
         * 关混响和换房间是同一个病根：湿声被一刀切断。
         * 契约：关的时候先淡到 0（30ms），淡完 reverbPreset 才变 0，
         * 输出里不许出现台阶、也不许掉到静音。
         */
        NativeAudioSession(sampleRate, 2).use { session ->
            assertTrue(session.loadIr(wav(FloatArray(2048) { i -> (Math.exp(-5.0 * i / 2048) * 0.5).toFloat() })))
            session.setReverb(preset = 4, wet = 1.0f)

            val input = tone(1024)
            var last = 0

            fun render(): ByteArray {
                val out = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
                session.feed(direct(input), 0, input.size, out, 0, 1f, false)
                val result = ByteArray(input.size)
                out.position(0)
                out.get(result)
                return result
            }

            fun stepOf(bytes: ByteArray): Int {
                val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var step = 0
                while (b.hasRemaining()) {
                    val v = b.get().toInt()
                    val d = abs(v - last)
                    if (d > step) step = d
                    last = v
                }
                return step
            }

            var baseline = 0
            repeat(6) { baseline = maxOf(baseline, stepOf(render())) }
            assertTrue("基线台阶异常（$baseline）", baseline > 0)

            session.setReverb(preset = 0, wet = 0f)

            var closing = 0
            var silentTail = 0
            repeat(8) {
                val bytes = render()
                closing = maxOf(closing, stepOf(bytes))
                val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var loud = 0
                while (b.hasRemaining()) if (abs(b.get().toInt()) > 200) loud++
                if (loud == 0) silentTail++
            }
            assertTrue(
                "关混响出现台阶（$closing vs 基线 $baseline）→ 又硬切了",
                closing <= baseline * 3 + 2000,
            )
            assertTrue("关混响后不该整段静音（干声还在）", silentTail == 0)
            assertEquals("淡出完成后预设必须归零", 0, session.reverbPreset)
        }
    }

    @Test
    fun irAtDifferentSampleRate_isResampled() {
        // 48k 的 IR 放进 44.1k 会话：必须走重采样而不是"当 44.1k 用"
        NativeAudioSession(sampleRate, 2).use { session ->
            val frames = 48_000
            val ir = FloatArray(frames) { i -> (Math.exp(-4.0 * i / frames) * 0.4).toFloat() }
            assertTrue(
                "48k 的 IR 应该能装载（内核负责重采样）",
                session.loadIr(wav(ir, rate = 48_000)),
            )
            session.setReverb(preset = 3, wet = 1.0f)
            assertTrue("重采样后应就绪", session.irReady)
            val dbg = session.convDebug()
            assertTrue("分区数应为 44.1k 下的长度（dbg=${dbg.joinToString()}）", dbg[2] > 0)
        }
    }
}

