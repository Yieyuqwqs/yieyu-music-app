package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** native 句柄并发守卫与门面参数校验：close 必须等在途入口退出才 destroy （否则音频线程拿
 * 悬空指针进 JNI 是 use-after-free）、destroy 只跑一次。 */
class NativeGuardTest {

    @Test
    fun withHandle_noHandleOrAfterCloseReturnsNull() {
        val destroyed = mutableListOf<Long>()
        val guard = NativeHandleGuard { destroyed += it }
        assertFalse(guard.isReady)
        assertNull(guard.withHandle { it })
        guard.install(42L)
        assertTrue(guard.isReady)
        assertEquals(42L, guard.withHandle { it })
        guard.close()
        assertEquals(listOf(42L), destroyed)
        assertFalse(guard.isReady)
        assertNull(guard.withHandle { it })
        // 幂等：重复 close 不重复 destroy
        guard.close()
        assertEquals(listOf(42L), destroyed)
    }

    @Test
    fun close_waitsForInFlightEntryBeforeDestroy() {
        val destroyed = AtomicInteger(0)
        val guard = NativeHandleGuard { destroyed.incrementAndGet() }
        guard.install(7L)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Thread {
            guard.withHandle {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val closer = Thread { guard.close() }.apply { start() }
        // 在途入口没退出前 destroy 绝不能跑
        closer.join(300)
        assertTrue("close 应阻塞等待在途入口", closer.isAlive)
        assertEquals(0, destroyed.get())
        release.countDown()
        worker.join(5_000)
        closer.join(5_000)
        assertEquals(1, destroyed.get())
        assertFalse(guard.isReady)
    }

    @Test
    fun linkageError_disablesPermanentlyAndDestroysOnce() {
        val destroyed = AtomicInteger(0)
        val guard = NativeHandleGuard { destroyed.incrementAndGet() }
        guard.install(9L)
        // 老 so 缺符号：本次返回 null、句柄关闭、后续入口直接失败不再进 JNI
        assertNull(guard.withHandle<Long> { throw UnsatisfiedLinkError("no symbol") })
        assertEquals(1, destroyed.get())
        assertEquals("no symbol", guard.fatalError)
        assertFalse(guard.isReady)
        var entered = false
        assertNull(guard.withHandle { entered = true; it })
        assertFalse(entered)
        guard.close()
        assertEquals(1, destroyed.get())
    }

    @Test
    fun ordinaryException_propagatesAndHandleStaysUsable() {
        val guard = NativeHandleGuard { }
        guard.install(3L)
        try {
            guard.withHandle<Long> { throw IllegalStateException("业务错误") }
            fail("普通异常应原样上抛")
        } catch (e: IllegalStateException) {
            assertEquals("业务错误", e.message)
        }
        assertTrue(guard.isReady)
        assertEquals(3L, guard.withHandle { it })
        guard.close()
    }

    @Test
    fun markFatal_degradesToUnavailable() {
        val guard = NativeHandleGuard { }
        guard.markFatal(UnsatisfiedLinkError("create missing"))
        guard.install(0L)
        assertFalse(guard.isReady)
        assertNull(guard.withHandle { it })
        assertEquals("create missing", guard.fatalError)
    }

    @Test
    fun validate_clampFiniteFallsBackOnNonFinite() {
        assertEquals(0.35f, NativeValidate.clampFinite(Float.NaN, 0f, 1f, 0.35f), 0f)
        assertEquals(0.35f, NativeValidate.clampFinite(Float.POSITIVE_INFINITY, 0f, 1f, 0.35f), 0f)
        assertEquals(1f, NativeValidate.clampFinite(2f, 0f, 1f, 0.35f), 0f)
        assertEquals(0f, NativeValidate.clampFinite(-2f, 0f, 1f, 0.35f), 0f)
        assertEquals(0.5f, NativeValidate.clampFinite(0.5f, 0f, 1f, 0.35f), 0f)
    }

    @Test
    fun validate_rateAndChannelsBounds() {
        assertTrue(NativeValidate.validRateChannels(44_100, 2))
        assertTrue(NativeValidate.validRateChannels(8_000, 1))
        assertTrue(NativeValidate.validRateChannels(768_000, 8))
        assertFalse(NativeValidate.validRateChannels(7_999, 2))
        assertFalse(NativeValidate.validRateChannels(768_001, 2))
        assertFalse(NativeValidate.validRateChannels(44_100, 0))
        assertFalse(NativeValidate.validRateChannels(44_100, 9))
    }

    @Test
    fun validate_bufferMustBeDirectLittleEndianWritable() {
        val direct = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(NativeValidate.isUsableBuffer(direct, writable = true))
        // 大端会让 native 按小端 PCM16 静默错读
        val bigEndian = ByteBuffer.allocateDirect(16).order(ByteOrder.BIG_ENDIAN)
        assertFalse(NativeValidate.isUsableBuffer(bigEndian, writable = true))
        val heap = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        assertFalse(NativeValidate.isUsableBuffer(heap, writable = true))
        val readOnly = direct.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN)
        assertFalse(NativeValidate.isUsableBuffer(readOnly, writable = true))
        assertTrue(NativeValidate.isUsableBuffer(readOnly, writable = false))
    }

    @Test
    fun validate_rangeWithinWindowOverflowSafe() {
        val buffer = ByteBuffer.allocateDirect(100).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(10)
        buffer.limit(60)
        assertTrue(NativeValidate.rangeWithinWindow(buffer, 10, 50))
        assertTrue(NativeValidate.rangeWithinWindow(buffer, 60, 0))
        assertFalse(NativeValidate.rangeWithinWindow(buffer, 9, 10))
        assertFalse(NativeValidate.rangeWithinWindow(buffer, 10, 51))
        assertFalse(NativeValidate.rangeWithinWindow(buffer, 61, 0))
        assertFalse(NativeValidate.rangeWithinWindow(buffer, 10, -1))
        // offset+length 溢出 Int 也不能误判通过
        assertFalse(NativeValidate.rangeWithinWindow(buffer, 10, Int.MAX_VALUE))
    }

    @Test
    fun validate_windowBufferSlicesAndKeepsLittleEndian() {
        val buffer = ByteBuffer.allocateDirect(100).order(ByteOrder.LITTLE_ENDIAN)
        // position=0 热路径零分配原样返回
        assertSame(buffer, NativeValidate.windowBuffer(buffer, 40))
        buffer.position(20)
        val window = NativeValidate.windowBuffer(buffer, 30)
        assertTrue(window.isDirect)
        assertEquals(ByteOrder.LITTLE_ENDIAN, window.order())
        assertEquals(0, window.position())
        assertEquals(30, window.limit())
        // 原 buffer 的 position/limit 不被改动
        assertEquals(20, buffer.position())
        assertEquals(100, buffer.limit())
    }

    @Test
    fun validate_sanitizeGains31Semantics() {
        // 空数组 = 全 0dB 清零，不是保留旧值
        assertArrayEquals(FloatArray(31), NativeValidate.sanitizeGains31(FloatArray(0)), 0f)
        val gains = NativeValidate.sanitizeGains31(
            floatArrayOf(3f, Float.NaN, 99f, -99f, Float.POSITIVE_INFINITY),
        )
        assertEquals(31, gains.size)
        assertEquals(3f, gains[0], 0f)
        assertEquals(0f, gains[1], 0f)
        assertEquals(48f, gains[2], 0f)
        assertEquals(-48f, gains[3], 0f)
        assertEquals(0f, gains[4], 0f)
        assertEquals(0f, gains[30], 0f)
        // 超过 31 截断
        assertEquals(31, NativeValidate.sanitizeGains31(FloatArray(40) { 1f }).size)
    }

    @Test
    fun validate_listenerNeedsNineFiniteValues() {
        assertTrue(NativeValidate.isValidListener(FloatArray(9) { 0f }))
        assertTrue(NativeValidate.isValidListener(FloatArray(12) { 0f }))
        assertFalse(NativeValidate.isValidListener(FloatArray(8) { 0f }))
        val withNan = FloatArray(9) { 0f }.also { it[8] = Float.NaN }
        assertFalse(NativeValidate.isValidListener(withNan))
        // 第 10 个值非有限不影响前 9 个朝向向量
        val extraNan = FloatArray(10) { 0f }.also { it[9] = Float.NaN }
        assertTrue(NativeValidate.isValidListener(extraNan))
    }

    @Test
    fun installIf_conditionGatesCreateAndLinkageErrorDegrades() {
        var created = 0
        val skipped = NativeHandleGuard { }
        skipped.installIf(false) { created++; 42L }
        assertEquals(0, created)
        assertFalse(skipped.isReady)
        assertNull(skipped.fatalError)
        val installed = NativeHandleGuard { }
        installed.installIf(true) { created++; 42L }
        assertEquals(1, created)
        assertTrue(installed.isReady)
        assertEquals(42L, installed.withHandle { it })
        val broken = NativeHandleGuard { }
        broken.installIf(true) { throw LinkageError("missing symbol") }
        assertFalse(broken.isReady)
        assertEquals("missing symbol", broken.fatalError)
    }

    private fun directBuffer(bytes: Int): ByteBuffer =
        ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun validate_pcm16ProcessContract() {
        val input = directBuffer(64)
        val output = directBuffer(64)
        assertTrue(NativeValidate.validPcm16Process(input, output, 8, 2))
        assertFalse(NativeValidate.validPcm16Process(input, output, 0, 2))
        assertFalse(NativeValidate.validPcm16Process(input, output, 8, 0))
        assertFalse(NativeValidate.validPcm16Process(input, output, 7, 2))
        // 堆缓冲 / 大端 / 只读输出都挡
        val heap = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        assertFalse(NativeValidate.validPcm16Process(heap, output, 8, 2))
        val bigEndian = directBuffer(64).order(ByteOrder.BIG_ENDIAN)
        assertFalse(NativeValidate.validPcm16Process(input, bigEndian, 8, 2))
        assertFalse(
            NativeValidate.validPcm16Process(input, output.asReadOnlyBuffer(), 8, 2),
        )
        // position 奇数不对齐样本；剩余字节不够整块也挡
        val shifted = directBuffer(64).apply { position(1) }
        assertFalse(NativeValidate.validPcm16Process(shifted, output, 8, 2))
        assertFalse(NativeValidate.validPcm16Process(input, output, 64, 2))
        assertTrue(NativeValidate.validPcm16Process(input, output, 32, 2))
    }

    @Test
    fun validate_windowAndHiresProcessContracts() {
        val input = directBuffer(64)
        val output = directBuffer(64)
        assertTrue(NativeValidate.validWindowProcess(input, output, 16, 4))
        assertFalse(NativeValidate.validWindowProcess(input, output, 0, 4))
        assertFalse(NativeValidate.validWindowProcess(input, output, 16, 0))
        assertFalse(NativeValidate.validWindowProcess(input, output, 18, 4))
        assertFalse(NativeValidate.validWindowProcess(input, output, 128, 4))
        assertTrue(NativeValidate.validHiresProcess(input, 8, output, 16, 2))
        assertFalse(NativeValidate.validHiresProcess(input, 0, output, 16, 2))
        assertFalse(NativeValidate.validHiresProcess(input, 8, output, 0, 2))
        assertFalse(NativeValidate.validHiresProcess(input, 8, output, 16, 0))
        assertFalse(NativeValidate.validHiresProcess(input, 8, output, 64, 2))
        assertEquals(1, NativeValidate.nativeFlag(true))
        assertEquals(0, NativeValidate.nativeFlag(false))
    }
}
