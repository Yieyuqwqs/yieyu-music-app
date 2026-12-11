package com.yieyu.core.domain.util

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 铃声剪辑 / 转码的纯逻辑：片段规划、淡入淡出增益、输出规格校验、
 * WAV 头、线性重采样。全部放 domain 用纯 JVM 单测钉住边界——
 * 「淡出最后一样本是不是 0」「192kHz 转 AAC 要不要重采样」这类事
 * 不该靠真机听感验证。Android 侧只负责 MediaCodec 解码/编码的搬运。
 */

// ---------------------------------------------------------------------------
// 铃声剪辑片段
// ---------------------------------------------------------------------------

/**
 * 一次剪辑的规划结果。所有时间已钳制到合法范围，执行层照着做即可，
 * 不再各自 clamp 一遍（两处钳制必然漂移）。
 */
data class ClipPlan(
    val startMs: Long,
    val endMs: Long,
    val fadeInMs: Long,
    val fadeOutMs: Long,
) {
    val durationMs: Long get() = endMs - startMs
}

object ClipPlanner {

    /** 铃声最短：太短听不出是什么歌，也防误触导出 0.1 秒的废文件 */
    const val MIN_CLIP_MS = 3_000L

    /** 铃声最长：系统铃声响铃周期一般不超过 60 秒，再长没有意义 */
    const val MAX_CLIP_MS = 60_000L

    /** 单侧淡入/淡出上限 */
    const val MAX_FADE_MS = 5_000L

    /**
     * 把用户选的起止/淡入淡出钳制成合法规划。
     * [durationMs] <= 0 表示源时长未知：此时只钳制片段自身长度，
     * 终点是否越界由执行层解码到文件尾自然结束（不编造时长）。
     * 返回 null = 选区本身不成立（终点不晚于起点等），UI 应如实提示。
     */
    fun plan(
        startMs: Long,
        endMs: Long,
        fadeInMs: Long,
        fadeOutMs: Long,
        durationMs: Long,
    ): ClipPlan? {
        val start = startMs.coerceAtLeast(0L)
        var end = endMs
        if (durationMs > 0L) end = end.coerceAtMost(durationMs)
        if (end <= start) return null
        if (end - start > MAX_CLIP_MS) end = start + MAX_CLIP_MS
        if (end - start < MIN_CLIP_MS) return null
        val clipMs = end - start
        // 淡入+淡出不能超过片段本身：先各钳到上限，再按比例缩到能放下
        var fadeIn = fadeInMs.coerceIn(0L, MAX_FADE_MS)
        var fadeOut = fadeOutMs.coerceIn(0L, MAX_FADE_MS)
        val fadeTotal = fadeIn + fadeOut
        if (fadeTotal > clipMs) {
            fadeIn = fadeIn * clipMs / fadeTotal
            fadeOut = clipMs - fadeIn
        }
        return ClipPlan(startMs = start, endMs = end, fadeInMs = fadeIn, fadeOutMs = fadeOut)
    }

    /**
     * 第 [frameIndex] 帧（0-based，相对片段起点）的增益 0..1。
     * 等功率曲线（sin/cos）而不是线性：线性淡入淡出在听感上中段会凹陷，
     * 等功率是音频剪辑的常规选择。片段总帧数 [totalFrames] 未知时传 <=0，
     * 此时只算淡入（淡出要知道终点，猜终点等于编造）。
     */
    fun gainAt(
        frameIndex: Long,
        totalFrames: Long,
        sampleRate: Int,
        fadeInMs: Long,
        fadeOutMs: Long,
    ): Float {
        if (sampleRate <= 0 || frameIndex < 0L) return 0f
        var gain = 1f
        val fadeInFrames = fadeInMs * sampleRate / 1000L
        if (fadeInFrames > 0L && frameIndex < fadeInFrames) {
            val phase = frameIndex.toDouble() / fadeInFrames
            gain = minOf(gain, sinGain(phase))
        }
        val fadeOutFrames = fadeOutMs * sampleRate / 1000L
        if (fadeOutFrames > 0L && totalFrames > 0L) {
            val framesLeft = totalFrames - frameIndex
            if (framesLeft <= fadeOutFrames) {
                val phase = framesLeft.toDouble() / fadeOutFrames
                gain = minOf(gain, sinGain(phase.coerceIn(0.0, 1.0)))
            }
        }
        return gain.coerceIn(0f, 1f)
    }

    /** sin(π/2 · x)：x=0 → 0，x=1 → 1，中段比线性更饱满 */
    private fun sinGain(x: Double): Float =
        kotlin.math.sin(PI / 2.0 * x.coerceIn(0.0, 1.0)).toFloat()

    /** 毫秒 → 帧数（四舍五入），采样率非法返回 0 */
    fun msToFrames(ms: Long, sampleRate: Int): Long =
        if (sampleRate <= 0 || ms <= 0L) 0L else (ms * sampleRate / 1000.0).roundToLong()
}

// ---------------------------------------------------------------------------
// 转码输出规格
// ---------------------------------------------------------------------------

/** 转码目标格式。能力边界如实写在这里，UI 直接引用，不另编一套说法。 */
enum class TranscodeTarget(
    val extension: String,
    val mimeType: String,
    val label: String,
    /** 如实标注：这个格式是什么、代价是什么 */
    val note: String,
) {
    M4A_AAC(
        extension = "m4a",
        mimeType = "audio/mp4a-latm",
        label = "M4A（AAC）",
        note = "系统 AAC 编码器输出，有损压缩；无损源转过来不会更清晰，只是更小、更通用",
    ),
    WAV_PCM16(
        extension = "wav",
        mimeType = "audio/x-wav",
        label = "WAV（PCM 16bit）",
        note = "无压缩 PCM，保留解码后的全部信息，但文件很大（约 10MB/分钟立体声）；" +
            "源本身是有损格式时转 WAV 不会找回丢失的细节",
    ),
}

object TranscodePlanner {

    /** AAC 可选码率（bps）。给三档，不给编码器撑不住的假档位 */
    val AAC_BITRATES = listOf(128_000, 192_000, 256_000)

    /** Android AAC 编码器稳妥支持的采样率上限；更高（如 96/192kHz）先重采样到 48kHz */
    const val AAC_MAX_SAMPLE_RATE = 48_000

    /** AAC 编码器采样率下限 */
    const val AAC_MIN_SAMPLE_RATE = 8_000

    /** 输出声道上限：AAC/WAV 都只出单/双声道，多声道取左右声道并如实标注 */
    const val MAX_OUTPUT_CHANNELS = 2

    data class OutputSpec(
        val sampleRate: Int,
        val channels: Int,
        /** 是否需要重采样（源采样率与输出不同） */
        val resample: Boolean,
        /** 是否丢弃了多余声道（源 >2 声道只取 L/R） */
        val droppedChannels: Boolean,
    )

    /**
     * 由源格式推导输出规格。返回 null = 这个源转不了
     * （采样率/声道数本身非法），执行层如实报错，不硬转。
     */
    fun outputSpec(
        target: TranscodeTarget,
        sourceSampleRate: Int,
        sourceChannels: Int,
    ): OutputSpec? {
        if (sourceSampleRate <= 0 || sourceChannels <= 0) return null
        val channels = sourceChannels.coerceAtMost(MAX_OUTPUT_CHANNELS)
        val sampleRate = when (target) {
            TranscodeTarget.M4A_AAC -> when {
                sourceSampleRate > AAC_MAX_SAMPLE_RATE -> AAC_MAX_SAMPLE_RATE
                sourceSampleRate < AAC_MIN_SAMPLE_RATE -> AAC_MIN_SAMPLE_RATE
                else -> sourceSampleRate
            }
            // WAV 保留源采样率（含 192kHz），不做无谓重采样
            TranscodeTarget.WAV_PCM16 -> sourceSampleRate
        }
        return OutputSpec(
            sampleRate = sampleRate,
            channels = channels,
            resample = sampleRate != sourceSampleRate,
            droppedChannels = sourceChannels > MAX_OUTPUT_CHANNELS,
        )
    }

    /** 码率钳制到可选档位：不在表里的取最近的下档，不传编码器不认的值 */
    fun clampAacBitrate(requestedBps: Int): Int =
        AAC_BITRATES.lastOrNull { it <= requestedBps } ?: AAC_BITRATES.first()

    /** 估算输出大小（字节）；时长未知返回 null，不编造数字 */
    fun estimateBytes(
        target: TranscodeTarget,
        durationMs: Long,
        aacBitrateBps: Int,
        sampleRate: Int,
        channels: Int,
    ): Long? {
        if (durationMs <= 0L) return null
        return when (target) {
            TranscodeTarget.M4A_AAC ->
                durationMs * clampAacBitrate(aacBitrateBps) / 8000L
            TranscodeTarget.WAV_PCM16 ->
                if (sampleRate <= 0 || channels <= 0) {
                    null
                } else {
                    WAV_HEADER_BYTES + durationMs * sampleRate * channels * 2L / 1000L
                }
        }
    }

    const val WAV_HEADER_BYTES = 44

    /**
     * WAV（RIFF/PCM16）文件头。[dataBytes] 未知时先传 0 占位，
     * 写完后用真实值重写头部（执行层 RandomAccessFile 回填）。
     * data 超过 4GB 时 RIFF 32 位长度装不下，调用方必须先拦
     * （[wavDataFits]），这里不静默截断。
     */
    fun wavHeader(sampleRate: Int, channels: Int, dataBytes: Long): ByteArray {
        require(sampleRate > 0 && channels > 0) { "WAV 采样率/声道数必须为正" }
        require(wavDataFits(dataBytes)) { "WAV 数据超过 RIFF 4GB 上限" }
        val byteRate = sampleRate * channels * 2
        val blockAlign = channels * 2
        val out = ByteArray(WAV_HEADER_BYTES)
        fun putAscii(offset: Int, text: String) {
            text.forEachIndexed { i, c -> out[offset + i] = c.code.toByte() }
        }
        fun putU32(offset: Int, value: Long) {
            for (i in 0..3) out[offset + i] = (value shr (8 * i)).toByte()
        }
        fun putU16(offset: Int, value: Int) {
            out[offset] = value.toByte()
            out[offset + 1] = (value shr 8).toByte()
        }
        putAscii(0, "RIFF")
        putU32(4, 36L + dataBytes)
        putAscii(8, "WAVE")
        putAscii(12, "fmt ")
        putU32(16, 16L) // fmt 块大小（PCM）
        putU16(20, 1) // PCM
        putU16(22, channels)
        putU32(24, sampleRate.toLong())
        putU32(28, byteRate.toLong())
        putU16(32, blockAlign)
        putU16(34, 16) // bits per sample
        putAscii(36, "data")
        putU32(40, dataBytes)
        return out
    }

    /** RIFF 长度是 32 位：data 必须 ≤ 0xFFFFFFFF-36 */
    fun wavDataFits(dataBytes: Long): Boolean =
        dataBytes in 0..(0xFFFF_FFFFL - 36L)
}

// ---------------------------------------------------------------------------
// 线性重采样（流式）
// ---------------------------------------------------------------------------

/**
 * 流式线性插值重采样器：把解码 PCM 从源采样率转到目标采样率。
 *
 * 为什么够用：转码/铃声场景里 96/192kHz → 48kHz 是整数倍下采样，
 * 线性插值的高频衰减听感上可接受；它不冒充专业 SRC，UI 标注
 * 「高采样率会重采样到 48kHz」即可。内存恒定：只保留上一帧尾巴。
 *
 * 输入输出都是交织 float PCM（-1..1），声道数固定。
 */
class LinearResampler(
    private val sourceRate: Int,
    private val targetRate: Int,
    private val channels: Int,
) {
    init {
        require(sourceRate > 0 && targetRate > 0 && channels > 0) {
            "重采样参数必须为正"
        }
    }

    /** 源帧步进：每输出一帧，源位置前进这么多帧 */
    private val step = sourceRate.toDouble() / targetRate

    /** 下一输出帧对应的源位置（相对已消费帧数的浮点位置） */
    private var nextSourcePos = 0.0

    /** 已消费的源帧总数（不含缓冲里的尾巴帧） */
    private var consumedFrames = 0L

    /** 上一块的最后一帧，跨块插值要用；首块为空 */
    private var tailFrame: FloatArray? = null

    val isIdentity: Boolean get() = sourceRate == targetRate

    /**
     * 处理一块交织 PCM，返回重采样后的交织 PCM。
     * 恒等变换（同采样率）直接返回入参，不拷贝。
     */
    fun process(input: FloatArray, frameCount: Int): FloatArray {
        if (isIdentity) return input
        if (frameCount <= 0) return FloatArray(0)
        val tail = tailFrame
        // 可用源帧 = tail（位置 consumedFrames-1）+ 本块 frameCount 帧
        val firstAvailablePos = if (tail != null) consumedFrames - 1 else consumedFrames
        val lastAvailablePos = consumedFrames + frameCount - 1
        val out = ArrayList<Float>(frameCount * channels)
        while (nextSourcePos <= lastAvailablePos) {
            val base = kotlin.math.floor(nextSourcePos).toLong()
            val frac = (nextSourcePos - base).toFloat()
            // 需要 base 与 base+1 两帧；base+1 还没到就等下一块
            if (base + 1 > lastAvailablePos && frac > 0f) break
            for (ch in 0 until channels) {
                val a = sampleAt(input, tail, firstAvailablePos, base, ch)
                val b = if (base + 1 <= lastAvailablePos) {
                    sampleAt(input, tail, firstAvailablePos, base + 1, ch)
                } else {
                    a
                }
                out += a + (b - a) * frac
            }
            nextSourcePos += step
        }
        // 保存本块最后一帧作尾巴，并推进已消费计数
        tailFrame = FloatArray(channels) { ch ->
            input[(frameCount - 1) * channels + ch]
        }
        consumedFrames += frameCount
        return FloatArray(out.size) { out[it] }
    }

    private fun sampleAt(
        input: FloatArray,
        tail: FloatArray?,
        firstAvailablePos: Long,
        pos: Long,
        channel: Int,
    ): Float {
        if (tail != null && pos == firstAvailablePos) return tail[channel]
        val indexInBlock = (pos - consumedFrames).toInt()
        return input[indexInBlock * channels + channel]
    }
}

// ---------------------------------------------------------------------------
// 文件名
// ---------------------------------------------------------------------------

object AudioFileNames {

    /**
     * 生成导出文件名：去掉路径分隔符与文件系统非法字符、压空白、限长。
     * [baseName] 全被清掉时用 [fallback]，保证永远有可用名字。
     */
    fun sanitize(baseName: String, extension: String, fallback: String = "audio"): String {
        // 入参是歌名一类的显示名、不是路径：分隔符替换为空格保留全部信息
        // （AC/DC 不能被截成 DC），替换后也不存在路径穿越面。
        val cleaned = baseName
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.')
            .take(MAX_BASE_CHARS)
            .trim()
        val base = cleaned.ifEmpty { fallback }
        val ext = extension.trim().trimStart('.').lowercase()
        return if (ext.isEmpty()) base else "$base.$ext"
    }

    /** 去掉已有扩展名（只去最后一个点之后且长度合理的一段） */
    fun stripExtension(fileName: String): String {
        val name = fileName.substringAfterLast('/').substringAfterLast('\\')
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && name.length - dot <= 6) name.substring(0, dot) else name
    }

    private const val MAX_BASE_CHARS = 80
}

/** float PCM（-1..1）→ PCM16，钳制防溢出回绕（爆音比削波难听得多） */
fun floatToPcm16(sample: Float): Short =
    (sample.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
