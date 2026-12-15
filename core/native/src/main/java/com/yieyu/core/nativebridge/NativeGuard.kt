package com.yieyu.core.nativebridge

import java.lang.ref.PhantomReference
import java.lang.ref.ReferenceQueue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock

/** native 句柄的并发守卫：所有 Native* 门面共用。 */
internal class NativeHandleGuard(
    private val destroy: (Long) -> Unit,
) {
    private val handle = AtomicLong(0L)
    private val lock = ReentrantReadWriteLock()

    /** 致命 JNI 错误（缺符号等）；非 null 后句柄永久停用 */
    @Volatile
    var fatalError: String? = null
        private set

    val isReady: Boolean get() = handle.get() != 0L && fatalError == null

    /** 构造期装入句柄（对象尚未发布给其它线程时调用） */
    fun install(created: Long) {
        handle.set(created)
    }

    /** 门面构造期唯一骨架：条件不成立（so 不可用/参数非法）不进 JNI；
     * [create] 抛 LinkageError（缺符号等）记致命错误、对象以不可用降级。
     * 条件在调用点求值（短路口径不变），[create] 只在条件成立时执行。 */
    fun installIf(condition: Boolean, create: () -> Long) {
        if (!condition) return
        try {
            install(create())
        } catch (e: LinkageError) {
            markFatal(e)
        }
    }

    /** 记录构造期致命错误（nativeCreate 缺符号等），对象以"不可用"降级 */
    fun markFatal(error: Throwable) {
        fatalError = error.message ?: error.javaClass.simpleName
    }

    /** 持读锁执行 [block]；句柄为 0 / 已致命停用时返回 null（不进 JNI）。[block] 抛
     * LinkageError 时停用并关闭句柄，返回 null；其它异常原样上抛。 */
    fun <T> withHandle(block: (Long) -> T): T? {
        var fatal = false
        lock.readLock().lock()
        try {
            val current = handle.get()
            if (current == 0L || fatalError != null) return null
            return block(current)
        } catch (e: LinkageError) {
            fatalError = e.message ?: e.javaClass.simpleName
            fatal = true
            return null
        } finally {
            lock.readLock().unlock()
            // 必须先放读锁再 close：ReentrantReadWriteLock 不支持读→写升级
            if (fatal) close()
        }
    }

    /** 幂等关闭：写锁内 getAndSet(0) 后 destroy，保证只 destroy 一次 */
    fun close() {
        lock.writeLock().lock()
        try {
            val current = handle.getAndSet(0L)
            if (current != 0L) {
                try {
                    destroy(current)
                } catch (e: LinkageError) {
                    // destroy 符号都缺：句柄已摘除，只能记录，native 对象随进程走
                    fatalError = e.message ?: e.javaClass.simpleName
                }
            }
        } finally {
            lock.writeLock().unlock()
        }
    }

    /** 兜底释放：owner 被 GC 回收而没显式 close 时，由回收线程 close 本守卫。 */
    fun registerForCleanup(owner: Any) {
        handle.get().takeIf { it != 0L }?.let { NativeReaper.register(owner, this) }
    }
}

/** PhantomReference 回收线程（进程内单例，守护线程，懒启动） */
private object NativeReaper {

    private class GuardRef(
        owner: Any,
        val guard: NativeHandleGuard,
        queue: ReferenceQueue<Any>,
    ) : PhantomReference<Any>(owner, queue)

    private val queue = ReferenceQueue<Any>()

    /** PhantomReference 本身必须被强引用持有，否则还没入队就被回收 */
    private val refs = ConcurrentHashMap.newKeySet<GuardRef>()

    @Volatile
    private var started = false

    fun register(owner: Any, guard: NativeHandleGuard) {
        ensureStarted()
        refs.add(GuardRef(owner, guard, queue))
    }

    private fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            Thread({
                while (true) {
                    val ref = try {
                        queue.remove() as GuardRef
                    } catch (e: InterruptedException) {
                        continue
                    }
                    refs.remove(ref)
                    try {
                        ref.guard.close()
                    } catch (e: Exception) {
                        // 兜底线程绝不能死；OOM 等 Error 不在这里吞
                    } catch (e: LinkageError) {
                        // 同上
                    }
                }
            }, "yieyu-native-reaper").apply { isDaemon = true }.start()
        }
    }
}

/** 门面统一的参数/缓冲区校验。 */
internal object NativeValidate {

    const val MIN_SAMPLE_RATE = 8_000
    const val MAX_SAMPLE_RATE = 768_000
    const val MAX_CHANNELS = 8

    /** 各参数的统一默认值（NaN 回退值），与 SpectrumAudioProcessor 的存储默认值一致 */
    const val DEFAULT_VINYL_AMOUNT = 0.35f
    const val DEFAULT_SURROUND_AMOUNT = 0.35f
    const val DEFAULT_SURROUND_SPEED_HZ = 0.12f
    const val DEFAULT_REVERB_WET = 0.35f
    const val DEFAULT_REVERB_DRY = 1.0f
    const val DEFAULT_REVERB_WET_GAIN = 0.84f
    const val MAX_REVERB_PRESET = 13
    const val MAX_REVERB_WET_GAIN = 3.0f

    fun finiteOr(value: Float, default: Float): Float =
        value.takeIf { it.isFinite() } ?: default

    /** 非有限回退 [default]，有限则夹到 [min, max] */
    fun clampFinite(value: Float, min: Float, max: Float, default: Float): Float =
        finiteOr(value, default).coerceIn(min, max)

    fun validRateChannels(sampleRate: Int, channels: Int): Boolean =
        sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE && channels in 1..MAX_CHANNELS

    /** direct + 小端；只读输出缓冲也在这里挡（native 直接写地址，只读会崩） */
    fun isUsableBuffer(buffer: ByteBuffer, writable: Boolean): Boolean =
        buffer.isDirect &&
            buffer.order() == ByteOrder.LITTLE_ENDIAN &&
            (!writable || !buffer.isReadOnly)

    /** 布尔转 native 标志位：true = 1，false = 0（Boolean 序 false < true） */
    fun nativeFlag(value: Boolean): Int = value.compareTo(false)

    /** PCM16 门面 process 的统一入参契约（9 个门面共用，逐项与原四段
     * 守卫等价）：样本数为正且整除声道数、双缓冲 direct 小端且输出可写、
     * position 样本对齐（以样本为单位传 JNI）、剩余字节够整块。短路顺序
     * 与原守卫一致：声道数非正时不做取模。 */
    fun validPcm16Process(
        input: ByteBuffer,
        output: ByteBuffer,
        sampleCount: Int,
        channels: Int,
    ): Boolean =
        sampleCount > 0 && channels > 0 && sampleCount % channels == 0 &&
            isUsableBuffer(input, writable = false) &&
            isUsableBuffer(output, writable = true) &&
            input.position() % 2 == 0 && output.position() % 2 == 0 &&
            sampleCount.toLong() * 2L <= input.remaining() &&
            sampleCount.toLong() * 2L <= output.remaining()

    /** 无 offset 窗口型 process（Eq31）的统一入参契约：字节数为正且整除
     * 帧字节数、双缓冲可用、剩余字节够整块。 */
    fun validWindowProcess(
        input: ByteBuffer,
        output: ByteBuffer,
        lengthBytes: Int,
        frameBytes: Int,
    ): Boolean =
        lengthBytes > 0 && frameBytes > 0 && lengthBytes % frameBytes == 0 &&
            isUsableBuffer(input, writable = false) &&
            isUsableBuffer(output, writable = true) &&
            lengthBytes <= input.remaining() &&
            lengthBytes <= output.remaining()

    /** 升频 process（Hires）的统一入参契约：入/出帧数与声道数为正、
     * 双缓冲可用、双侧剩余字节够整帧。 */
    fun validHiresProcess(
        input: ByteBuffer,
        inputFrames: Int,
        output: ByteBuffer,
        outCapacityFrames: Int,
        channels: Int,
    ): Boolean =
        inputFrames > 0 && outCapacityFrames > 0 && channels > 0 &&
            isUsableBuffer(input, writable = false) &&
            isUsableBuffer(output, writable = true) &&
            inputFrames.toLong() * channels.toLong() * 2L <= input.remaining() &&
            outCapacityFrames.toLong() * channels.toLong() * 2L <= output.remaining()

    /** offset, offset+length) 是否完整落在 buffer 的 position, limit
     * 窗口内。用减法判界，offset+length 溢出 Int 也不会误判通过。 */
    fun rangeWithinWindow(buffer: ByteBuffer, offset: Int, length: Int): Boolean =
        length >= 0 && offset >= buffer.position() && offset <= buffer.limit() &&
            length <= buffer.limit() - offset

    /** 无 offset 参数的 JNI 入口（Eq31/Hires）用的窗口契约：
     * 从 position 起处理 [lengthBytes] 字节。 */
    fun windowBuffer(buffer: ByteBuffer, lengthBytes: Int): ByteBuffer =
        buffer.takeIf { it.position() == 0 } ?: run {
            val duplicate = buffer.duplicate()
            duplicate.limit(buffer.position() + lengthBytes)
            duplicate.slice().apply { order(ByteOrder.LITTLE_ENDIAN) }
        }

    /** 31 段增益统一语义：空数组 = 全 0dB（清零，不是"保留旧值"）；不足 31 补 0，超过截断；非有限段回退 0dB，
     * 有限段夹到 ±48dB。 */
    fun sanitizeGains31(gainsDb: FloatArray): FloatArray {
        val out = FloatArray(31)
        val count = minOf(gainsDb.size, 31)
        for (i in 0 until count) {
            out[i] = clampFinite(gainsDb[i], -48f, 48f, 0f)
        }
        return out
    }

    /** offset 窗口型 feed（Silence/Waveform/TempoKey 共用）：帧对齐、缓冲可用、
     * [offsetBytes, offsetBytes+lengthBytes) 落在窗口内。短路顺序与原守卫一致。 */
    fun validOffsetFeed(
        buffer: ByteBuffer,
        offsetBytes: Int,
        lengthBytes: Int,
        frameBytes: Int,
    ): Boolean =
        lengthBytes > 0 && frameBytes > 0 && lengthBytes % frameBytes == 0 &&
            isUsableBuffer(buffer, writable = false) &&
            rangeWithinWindow(buffer, offsetBytes, lengthBytes)

    /** HRTF 朝向：至少 9 个值且前 9 个全有限才有效（不足 9 拒绝，不补零发零向量） */
    fun isValidListener(values: FloatArray): Boolean =
        values.size >= 9 && (0 until 9).all { values[it].isFinite() }
}

/** 门面统一门控骨架：校验通过才进 [block]（多为 JNI），否则回退 [fallback]。
 * 条件在调用点求值、短路口径不变；[block] 结果可空时 [fallback] 须同为可空。 */
internal inline fun <T> Boolean.whenValid(fallback: T, block: () -> T): T =
    takeIf { it }?.let { block() } ?: fallback

/** 有限值钳制：非有限返回 null（调用方据此拒绝且不改旧值），有限夹到 [min, max] */
internal fun Float.finiteCoercedOrNull(min: Float, max: Float): Float? =
    takeIf { it.isFinite() }?.coerceIn(min, max)
