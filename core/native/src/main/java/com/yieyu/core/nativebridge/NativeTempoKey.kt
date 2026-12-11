package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * BPM + 调性检测的 JNI 外壳（频谱通量自相关 + 色度图模板相关，
 * 内核在 `dsp/tempo_key.h`，主机数值验证见
 * `core/native/src/test/host/tempo_key_host_test.cpp`）。
 *
 * 用法与波形同构：处理器持有实例，音频线程把**处理前的原始输入**
 * [feed] 进来（EQ/混响/倍速不能把节拍调性带偏）；UI/播放器线程低频
 * [snapshot] 取 BPM/调性/置信度，节拍脉冲走同一快照的
 * pulseStrength/pulseAgeSeconds（[beatPulse] 折算衰减，不另起时钟）。
 * 切歌 [reset]，否则上一首的包络/色度会算到下一首头上。
 * 缓存命中时 [setAccumulationEnabled] 关累积：只留 onset 脉冲，
 * 不重复算已缓存的 BPM/调性。
 *
 * 诚实语义：数据不足/节拍不明显时 bpm=0、keyPc=-1，摘要如实说
 * 「分析中/未知」，绝不编一个数出来。
 *
 * 降级契约：so 未加载 / 缺符号 / 参数非法时构造**不抛异常**，
 * [isReady] 为 false，[snapshot] 返回 [Snapshot.UNKNOWN]。
 * 缓冲区契约：direct + 小端；offset/length 为整帧字节且落在窗口内。
 */
class NativeTempoKey(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

    init {
        if (NativeAudioBridge.isUsable &&
            NativeValidate.validRateChannels(sampleRate, channels)
        ) {
            try {
                guard.install(nativeCreate(sampleRate, channels))
            } catch (e: LinkageError) {
                guard.markFatal(e)
            }
        }
        guard.registerForCleanup(this)
    }

    /**
     * 音频线程：喂交错 PCM16（攒满 hop 做一次 FFT，预分配零锁）。
     * @return 消费的帧数；0 表示没喂进去（参数非法/缓冲不够/未就绪）
     */
    fun feed(input: ByteBuffer, offsetBytes: Int, lengthBytes: Int): Int {
        val frameBytes = channels * 2
        if (lengthBytes <= 0 || frameBytes <= 0 || lengthBytes % frameBytes != 0) {
            return 0
        }
        if (!NativeValidate.isUsableBuffer(input, writable = false)) return 0
        if (!NativeValidate.rangeWithinWindow(input, offsetBytes, lengthBytes)) {
            return 0
        }
        val frames = lengthBytes / frameBytes
        val consumed = guard.withHandle { handle ->
            nativeFeed(handle, input, offsetBytes, lengthBytes, channels)
        } ?: 0
        return if (consumed in 0..frames) consumed else 0
    }

    /** 清空累积（切歌时调）；下一块 feed 开头生效，在此之前 snapshot 为未知 */
    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 缓存命中关累积（只留脉冲）；恢复分析时打开并配合 [reset] */
    fun setAccumulationEnabled(enabled: Boolean): Boolean =
        guard.withHandle { nativeSetAccumulation(it, enabled) } != null

    /** 非音频线程：取当前估计。未就绪/数据不足时 bpm=0、keyPc=-1 */
    fun snapshot(): Snapshot {
        val floats = FloatArray(9)
        val longs = LongArray(1)
        val ok = guard.withHandle { nativeSnapshot(it, floats, longs) }
            ?: return Snapshot.UNKNOWN
        if (!ok) return Snapshot.UNKNOWN
        return Snapshot(
            bpm = floats[0].takeIf { it.isFinite() && it > 0f } ?: 0f,
            bpmConfidence = floats[1].coerceIn(0f, 1f),
            keyPc = floats[2].toInt().takeIf { it in 0..11 } ?: -1,
            keyMinor = floats[3] > 0.5f,
            keyConfidence = floats[4].coerceIn(0f, 1f),
            energy = floats[5].coerceIn(0f, 1f),
            analyzedSeconds = floats[6].coerceAtLeast(0f),
            pulseStrength = floats[7].coerceIn(0f, 1f),
            pulseAgeSeconds = floats[8],
            onsetCount = longs[0].coerceAtLeast(0L),
        )
    }

    /**
     * 节拍脉冲当前值 0..1（轻量通路，不跑自相关）：onset 强度按年龄
     * 指数衰减。可视化在既有频谱节拍（20fps）里取，不新增动画循环；
     * 无 onset/年龄过大恒 0。
     */
    fun beatPulse(): Float {
        val floats = FloatArray(2)
        val ok = guard.withHandle { nativePulse(it, floats) } ?: return 0f
        if (!ok) return 0f
        return Snapshot.pulseValue(floats[0].coerceIn(0f, 1f), floats[1])
    }

    /**
     * 短时色度（和弦估计用，2Hz 取）：12 维 0=C..11=B，非负未归一，
     * 半衰期约 0.35s，不受累积开关影响。未就绪/失败返回 null，
     * 调用方如实显示「未识别」，不拿零向量编和弦。
     */
    fun chromaSnapshot(): FloatArray? {
        val floats = FloatArray(13)
        val ok = guard.withHandle { nativeChroma(it, floats) } ?: return null
        if (!ok) return null
        if (floats.any { !it.isFinite() || it < 0f }) return null
        return floats.copyOf(12)
    }

    override fun close() {
        guard.close()
    }

    data class Snapshot(
        /** BPM；0 = 未知（数据不足/节拍不明显），不要当 0 BPM 显示 */
        val bpm: Float,
        /** BPM 置信度 0..1 */
        val bpmConfidence: Float,
        /** 主音音级 0=C .. 11=B；-1 = 未知 */
        val keyPc: Int,
        /** true = 小调，false = 大调；keyPc=-1 时无意义 */
        val keyMinor: Boolean,
        /** 调性置信度 0..1 */
        val keyConfidence: Float,
        /** 能量 0..1（情绪歌单打底） */
        val energy: Float,
        /** 已累积分析时长（秒） */
        val analyzedSeconds: Float,
        /** 最近 onset 强度 0..1 */
        val pulseStrength: Float,
        /** 距最近 onset 秒数；-1 = 从未触发 */
        val pulseAgeSeconds: Float,
        val onsetCount: Long,
    ) {
        val hasBpm: Boolean get() = bpm > 0f
        val hasKey: Boolean get() = keyPc in 0..11

        /** 歌曲信息一行摘要，如「128 BPM · 置信 82%」；未知如实说 */
        val bpmSummary: String
            get() = when {
                hasBpm -> "${bpm.roundToInt()} BPM · 置信 " +
                    "${(bpmConfidence * 100).roundToInt()}%"
                analyzedSeconds < MIN_BPM_SECONDS ->
                    "分析中 · 已分析 ${analyzedSeconds.toInt()}s"
                else -> "未知（节拍不明显）"
            }

        /** 歌曲信息一行摘要，如「C 大调 · 置信 76%」；未知如实说 */
        val keySummary: String
            get() = when {
                hasKey -> "${KEY_NAMES[keyPc]} ${if (keyMinor) "小调" else "大调"}" +
                    " · 置信 ${(keyConfidence * 100).roundToInt()}%"
                analyzedSeconds < MIN_KEY_SECONDS ->
                    "分析中 · 已分析 ${analyzedSeconds.toInt()}s"
                else -> "未知（调性不明显）"
            }

        /**
         * 节拍脉冲当前值 0..1：onset 强度按年龄指数衰减（时间常数约
         * 180ms）。可视化在既有频谱节拍（20fps）里取这个值缩放，
         * 不新增动画循环；年龄过大/从未触发恒 0，画面自然静止。
         */
        fun beatPulse(): Float = pulseValue(pulseStrength, pulseAgeSeconds)

        companion object {
            val UNKNOWN = Snapshot(
                bpm = 0f, bpmConfidence = 0f, keyPc = -1, keyMinor = false,
                keyConfidence = 0f, energy = 0f, analyzedSeconds = 0f,
                pulseStrength = 0f, pulseAgeSeconds = -1f, onsetCount = 0L,
            )
            /** 与内核 kTempoKeyMinBpmSeconds 对齐，摘要文案据此分「分析中/未知」 */
            const val MIN_BPM_SECONDS = 10f
            const val MIN_KEY_SECONDS = 6f
            private const val PULSE_DECAY_SECONDS = 0.18f
            private const val PULSE_WINDOW_SECONDS = 0.6f

            /** 脉冲衰减唯一口径：强度 × exp(-年龄/180ms)，超 600ms 归零 */
            internal fun pulseValue(strength: Float, ageSeconds: Float): Float {
                if (ageSeconds < 0f || ageSeconds > PULSE_WINDOW_SECONDS) {
                    return 0f
                }
                return (strength *
                    exp(-ageSeconds / PULSE_DECAY_SECONDS)).coerceIn(0f, 1f)
            }
            val KEY_NAMES = listOf(
                "C", "C♯", "D", "D♯", "E", "F",
                "F♯", "G", "G♯", "A", "A♯", "B",
            )
        }
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeReset(handle: Long)
    private external fun nativeSetAccumulation(handle: Long, enabled: Boolean)
    private external fun nativeFeed(
        handle: Long,
        input: ByteBuffer,
        offsetBytes: Int,
        lengthBytes: Int,
        channels: Int,
    ): Int

    private external fun nativePulse(handle: Long, floats: FloatArray): Boolean

    private external fun nativeChroma(handle: Long, floats: FloatArray): Boolean

    private external fun nativeSnapshot(
        handle: Long,
        floats: FloatArray,
        longs: LongArray,
    ): Boolean

    companion object {
        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
