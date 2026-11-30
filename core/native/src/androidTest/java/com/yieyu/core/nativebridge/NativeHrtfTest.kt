package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 头追空间音频（HRTF）的仪器测试。
 *
 * 这一条专门防"假数据"：老项目的教训是 CMake 编了个 stub，
 * 开关能点、界面显示已开启，其实一点 HRTF 都没跑。
 * 所以这里把三件事分开验：
 *   1. SDK 到底可用不可用 —— 不可用就明确跳过（assume），不伪造通过
 *   2. 关着的时候必须逐字节直通（不许偷偷改样本、也不许加延迟）
 *   3. 开着的时候左右声道必须真的不一样（双耳线索存在），且输出不出界
 */
class NativeHrtfTest {

    private val sampleRate = 44_100

    /**
     * @param leftOnly true 时只给左声道信号。
     *
     * 这条很关键：**左右同相的输入在 HRTF 下本来就该左右一样**——
     * 居中的声音没有方位信息，双耳听到的内容相同，这是物理正确的。
     * 想验证"双耳线索存在"，必须给非对称素材（这里用只响左声道）。
     */
    private fun tone(frames: Int, freq: Double = 440.0, leftOnly: Boolean = false): ByteArray {
        val shorts = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val v = (Math.sin(2.0 * Math.PI * freq * i / sampleRate) * 12000.0).toInt().toShort()
            shorts[i * 2] = v
            shorts[i * 2 + 1] = if (leftOnly) 0 else v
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
    fun disabled_isByteIdentical() {
        NativeAudioSession(sampleRate, 2).use { session ->
            session.setHrtf(false)
            val input = tone(1024)
            val output = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
            session.feed(direct(input), 0, input.size, output, 0, 1f, false)
            val result = ByteArray(input.size)
            output.position(0)
            output.get(result)
            assertArrayEquals("HRTF 关闭时必须逐字节直通", input, result)
        }
    }

    @Test
    fun whenAvailable_renderIsBinauralAndFinite() {
        NativeAudioSession(sampleRate, 2).use { session ->
            val enabled = session.setHrtf(true)
            println("HRTF diag: setHrtf=$enabled ready=${session.hrtfReady} debug=${session.hrtfDebug().joinToString()}")
            // 没有 Steam Audio SDK 时如实跳过——重点是"不可用不等于通过"
            org.junit.Assume.assumeTrue("这轮构建没有 Steam Audio SDK，HRTF 不可用", enabled)
            assertTrue("setHrtf 成功但 ready 为 false", session.hrtfReady)


            // 默认朝向：右=+X 上=+Y 前=-Z
            session.setHrtfListener(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, -1f))

            // 喂 8192 帧（约 186ms）：Steam Audio 的 Ambisonics 双耳渲染内部有上千样本延迟，
            // 喂 2048 帧时输出还全是零，会误判成"链没接上"。
            // 只用左声道发声：对称输入在双耳渲染下必然左右相同，测不出方向。
            //
            // 为什么要喂多轮：这条在 CI 上出现过"相邻两次运行一次绿一次红"的抖动，
            // 说明它依赖渲染器内部缓冲被填满的时机（模拟器上的初始化抖动）。
            // 做法是喂满几轮，取**最后一轮**的输出判定——链子真断了会一直静音，
            // 只是慢启动的就不会误报；同时把 hrtfDebug 打出来，红了也有据可查。
            val frames = 8192
            val input = tone(frames, leftOnly = true)
            var result = ByteArray(input.size)
            repeat(3) {
                val output = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
                session.feed(direct(input), 0, input.size, output, 0, 1f, false)
                output.position(0)
                output.get(result)
            }
            val warmupDbg = session.hrtfDebug()
            println(
                "HRTF diag: 三轮喂完 debug=${warmupDbg.joinToString()} " +
                    "首样本=${if (result.isNotEmpty()) result[0] else 0} 长度=${result.size}",
            )



            val shorts = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var leftPeak = 0
            var rightPeak = 0
            var diffSum = 0L
            var pairs = 0
            while (shorts.remaining() >= 2) {
                val l = shorts.get().toInt()
                val r = shorts.get().toInt()
                if (kotlin.math.abs(l) > leftPeak) leftPeak = kotlin.math.abs(l)
                if (kotlin.math.abs(r) > rightPeak) rightPeak = kotlin.math.abs(r)
                diffSum += kotlin.math.abs(l - r)
                pairs++
            }

            assertTrue(
                "输出全是静音：HRTF 链没接上。hrtfDebug=${warmupDbg.joinToString()} " +
                    "（[0]可用 [1]渲染块数 [2]最近左右差 [3]保留）",
                leftPeak > 0 && rightPeak > 0,
            )

            // 只响左声道时，右耳应当明显小于左耳（头影衰减）且两耳内容不同
            assertTrue("左右完全一样：这不是双耳渲染（听不出方向）", diffSum > 0)
            assertTrue(
                "右耳应比左耳明显轻（头影效应），实际 L=$leftPeak R=$rightPeak",
                rightPeak < leftPeak,
            )

            assertTrue("输出越界（会有爆音）", leftPeak <= 32767 && rightPeak <= 32767)

            val dbg = session.hrtfDebug()
            assertEquals("调试项 [0] 应为可用", 1, dbg[0])
            assertTrue("渲染块数应大于 0，实际 ${dbg[1]}", dbg[1] > 0)
            assertTrue("最近一块左右差应为正，实际 ${dbg[2]}", dbg[2] > 0)
        }
    }
}
