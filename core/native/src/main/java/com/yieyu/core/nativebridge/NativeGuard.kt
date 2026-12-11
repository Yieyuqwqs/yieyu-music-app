package com.yieyu.core.nativebridge

import java.lang.ref.PhantomReference
import java.lang.ref.ReferenceQueue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * native 句柄的并发守卫：所有 Native* 门面共用。
 *
 * ## 为什么不能只用 @Volatile + getAndSet(0)
 * `close()` 用 getAndSet(0) 后 destroy，只能保证 destroy 只跑一次；
 * 但音频线程可能**已经读到旧句柄、还没进 JNI**，destroy 抢先把对象释放，
 * 随后 feed 拿着悬空指针进 native —— 这是 use-after-free，不是竞态小毛病。
 * （除非 native 层做延迟回收/refcount，否则 Kotlin 侧必须自己互斥。）
 *
 * ## 做法
 * - 所有入口走 [withHandle]：持**读锁**进 JNI，多个入口可并发；
 * - [close] 持**写锁**：等所有在途入口退出后才 getAndSet(0) + destroy；
 * - 读锁无竞争时只是一次 CAS，不分配；close 稀有，短暂阻塞音频线程可接受
 *   （换歌/seek 本来就要重建管道）。
 * - JNI 抛 [LinkageError]（老 so 缺符号）视为致命：记录 [fatalError]、
 *   关闭句柄、后续入口直接失败，不再每帧重复抛。OOM 等 Error 不吞。
 */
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

    /** 记录构造期致命错误（nativeCreate 缺符号等），对象以"不可用"降级 */
    fun markFatal(error: Throwable) {
        fatalError = error.message ?: error.javaClass.simpleName
    }

    /**
     * 持读锁执行 [block]；句柄为 0 / 已致命停用时返回 null（不进 JNI）。
     * [block] 抛 LinkageError 时停用并关闭句柄，返回 null；其它异常原样上抛。
     */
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

    /**
     * 兜底释放：owner 被 GC 回收而没显式 close 时，由回收线程 close 本守卫。
     * minSdk 24 没有 java.lang.ref.Cleaner（API 33+），用 PhantomReference 自实现。
     * 注意 [destroy] 绝不能捕获 owner，否则 owner 永远不可达不了、兜底永不触发；
     * 各门面传的都是 companion 的 @JvmStatic external 引用，不捕获实例。
     */
    fun registerForCleanup(owner: Any) {
        if (handle.get() != 0L) NativeReaper.register(owner, this)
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

/**
 * 门面统一的参数/缓冲区校验。原则：
 * - 非有限浮点（NaN/±Inf）一律回退到该参数的默认值（coerceIn 挡不住 NaN）；
 * - 缓冲区必须是 direct + 小端（native 按小端 PCM16 解释，大端静默错读）；
 * - offset/length 必须落在 [position, limit] 窗口内，防溢出写法，不进 JNI 就拒绝。
 */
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
        if (value.isFinite()) value else default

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

    /**
     * [offset, offset+length) 是否完整落在 buffer 的 [position, limit] 窗口内。
     * 用减法判界，offset+length 溢出 Int 也不会误判通过。
     */
    fun rangeWithinWindow(buffer: ByteBuffer, offset: Int, length: Int): Boolean {
        if (length < 0 || offset < buffer.position() || offset > buffer.limit()) return false
        return length <= buffer.limit() - offset
    }

    /**
     * 无 offset 参数的 JNI 入口（Eq31/Hires/LosslessProbe）用的窗口契约：
     * 从 position 起处理 [lengthBytes] 字节。position=0 时原样返回（零分配热路径）；
     * position>0 时返回 slice（direct，地址已偏移），调用方已校验 length<=remaining。
     * 注意 slice() 的 order 默认大端，必须显式设回小端。
     */
    fun windowBuffer(buffer: ByteBuffer, lengthBytes: Int): ByteBuffer {
        if (buffer.position() == 0) return buffer
        val duplicate = buffer.duplicate()
        duplicate.limit(buffer.position() + lengthBytes)
        val slice = duplicate.slice()
        slice.order(ByteOrder.LITTLE_ENDIAN)
        return slice
    }

    /**
     * 31 段增益统一语义：空数组 = 全 0dB（清零，不是"保留旧值"）；
     * 不足 31 补 0，超过截断；非有限段回退 0dB，有限段夹到 ±48dB。
     */
    fun sanitizeGains31(gainsDb: FloatArray): FloatArray {
        val out = FloatArray(31)
        val count = minOf(gainsDb.size, 31)
        for (i in 0 until count) {
            out[i] = clampFinite(gainsDb[i], -48f, 48f, 0f)
        }
        return out
    }

    /** HRTF 朝向：至少 9 个值且前 9 个全有限才有效（不足 9 拒绝，不补零发零向量） */
    fun isValidListener(values: FloatArray): Boolean {
        if (values.size < 9) return false
        for (i in 0 until 9) if (!values[i].isFinite()) return false
        return true
    }
}
