package com.yieyu.core.domain.util

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 音乐厅卷积 IR 库的纯逻辑（可单测）：合成场馆 IR 参数化生成 +
 * 用户导入 IR 的 WAV 解析校验与归一化。
 *
 * 合成 IR 是**模型生成、非实测采样**（界面必须如实标注）：
 * 早期反射 = 一串离散反射脉冲（延迟/增益/声像按场馆参数生成），
 * 晚期混响 = 指数衰减的去相关立体声噪声，经随时间下移的低通
 * （空气吸收/墙面阻尼：高频衰减快于低频）与 90Hz 高通（去隆隆声）
 * 整形。衰减包络 exp(-6.9078·t/RT60)，t=RT60 时恰 -60dB。
 * 生成是确定性的（固定种子 PRNG）：同一场馆每次生成的 IR 逐样本
 * 一致，试听切换不跳变，也不需要把合成 IR 存成文件占空间。
 *
 * 导入 IR：WAV 解析校验与 native wav_reader.h 同一口径
 * （PCM 8/16/24/32 位、float32、EXTENSIBLE 子格式 1/3；
 * 声道只收 1/2/4 —— 卷积内核的真立体声矩阵只支持这三种），
 * 时长上限 4 秒（与卷积内核一致，超限在解码分配前按文件头拒绝），
 * 文件上限 16MB。校验通过后解码、峰值归一化到 -1dBFS、
 * 重编码为 16 位 WAV 存储：存下来的文件电平统一，
 * 且把 float/24 位等格式收敛成内核必吃的格式。
 * 峰值低于 -50dBFS 的文件判定为近乎静音拒绝——把噪声底
 * 放大几十 dB 当 IR 只会糊成一片，不假装导入成功。
 *
 * 播放侧归一化另有卷积内核的 RMS 电平标定（-49dBFS 参考，
 * 见 convolver.h），合成与导入 IR 走同一条装载路径、同一标定，
 * 切换试听时响度可比。
 */
object IrLibrary {

    /** 导入文件大小上限（字节）：4 秒 float 立体声约 1.4MB，16MB 已很宽裕 */
    const val MAX_IMPORT_BYTES = 16 * 1024 * 1024

    /** IR 时长上限（秒）：与卷积内核 kMaxIrSeconds 一致 */
    const val MAX_DURATION_SECONDS = 4.0f

    /** IR 时长下限（秒）：短于此多半是误选了音效/提示音文件 */
    const val MIN_DURATION_SECONDS = 0.05f

    /** 归一化目标峰值（-1dBFS，留 1dB 余量防重编码量化顶格） */
    const val TARGET_PEAK = 0.891f

    /** 峰值低于此 dBFS 判定近乎静音，拒绝导入 */
    const val MIN_PEAK_DB = -50f

    /** 合成 IR 的生成采样率（卷积内核会按会话采样率重采样） */
    const val SYNTH_SAMPLE_RATE = 44_100

    /**
     * 一个合成场馆的参数。全部是声学模型参数、不是采样数据：
     * [rt60Seconds] 混响时间，[preDelayMs] 直达声到首个反射的间隔
     * （场馆越大越长），[earlyCount]/[earlySpacingMs] 早期反射密度，
     * [dampingStartHz]→[dampingEndHz] 晚期混响低通截止随时间的下移
     * （高频先衰减），[dry]/[wetGain] 与内置房间同口径的校准干湿量。
     */
    data class SynthVenue(
        val id: String,
        val label: String,
        val hint: String,
        val rt60Seconds: Float,
        val preDelayMs: Float,
        val earlyCount: Int,
        val earlySpacingMs: Float,
        val dampingStartHz: Float,
        val dampingEndHz: Float,
        val dry: Float,
        val wetGain: Float,
        val seed: Long,
    )

    /** 合成场馆目录（模型生成，非实测；不可删除，见界面标注） */
    val SYNTH_VENUES: List<SynthVenue> = listOf(
        SynthVenue(
            id = "studio", label = "录音棚小厅",
            hint = "RT60 0.7s · 短预延迟，干声靠前、空间感克制",
            rt60Seconds = 0.7f, preDelayMs = 8f,
            earlyCount = 10, earlySpacingMs = 6f,
            dampingStartHz = 9000f, dampingEndHz = 3500f,
            dry = 1.0f, wetGain = 0.7f, seed = 0x51AB3L,
        ),
        SynthVenue(
            id = "chamber", label = "室内乐厅",
            hint = "RT60 1.4s · 早期反射密，弦乐/室内乐的近距离厅堂感",
            rt60Seconds = 1.4f, preDelayMs = 16f,
            earlyCount = 16, earlySpacingMs = 9f,
            dampingStartHz = 11000f, dampingEndHz = 4200f,
            dry = 0.9f, wetGain = 0.9f, seed = 0x72CD5L,
        ),
        SynthVenue(
            id = "concert", label = "音乐厅",
            hint = "RT60 2.0s · 经典交响乐厅，尾巴明亮而不过分",
            rt60Seconds = 2.0f, preDelayMs = 24f,
            earlyCount = 18, earlySpacingMs = 12f,
            dampingStartHz = 12000f, dampingEndHz = 4500f,
            dry = 0.85f, wetGain = 1.0f, seed = 0x93EF7L,
        ),
        SynthVenue(
            id = "opera", label = "歌剧院",
            hint = "RT60 1.8s · 中频丰厚，阻尼更重、人声靠前",
            rt60Seconds = 1.8f, preDelayMs = 20f,
            earlyCount = 15, earlySpacingMs = 11f,
            dampingStartHz = 8000f, dampingEndHz = 3000f,
            dry = 0.9f, wetGain = 0.95f, seed = 0xA41B9L,
        ),
        SynthVenue(
            id = "cathedral", label = "大教堂",
            hint = "RT60 3.6s · 长尾巴+强阻尼，管风琴/合唱的石质空间",
            rt60Seconds = 3.6f, preDelayMs = 42f,
            earlyCount = 12, earlySpacingMs = 22f,
            dampingStartHz = 7000f, dampingEndHz = 2200f,
            dry = 0.8f, wetGain = 1.1f, seed = 0xB62D1L,
        ),
        SynthVenue(
            id = "arena", label = "体育馆",
            hint = "RT60 3.2s · 预延迟长、早期反射稀疏，大场馆的空旷感",
            rt60Seconds = 3.2f, preDelayMs = 65f,
            earlyCount = 8, earlySpacingMs = 34f,
            dampingStartHz = 9000f, dampingEndHz = 2800f,
            dry = 0.75f, wetGain = 1.05f, seed = 0xC83F3L,
        ),
    )

    fun venue(id: String?): SynthVenue? =
        SYNTH_VENUES.firstOrNull { it.id == id }

    /**
     * 生成合成场馆的立体声 IR（交错 float，峰值归一化到 [TARGET_PEAK]）。
     * 时长 = min(3.9s, RT60×1.02 + 预延迟)，不超卷积内核 4 秒上限。
     * 确定性：同场馆同采样率逐样本一致。
     */
    fun generateStereo(
        venue: SynthVenue,
        sampleRate: Int = SYNTH_SAMPLE_RATE,
    ): FloatArray {
        val rate = sampleRate.coerceIn(8_000, 192_000)
        val durationSeconds = minOf(
            3.9f,
            venue.rt60Seconds * 1.02f + venue.preDelayMs / 1000f,
        )
        val frames = (durationSeconds * rate).roundToInt().coerceAtLeast(1)
        val out = FloatArray(frames * 2)
        val preDelayFrames = (venue.preDelayMs / 1000f * rate).roundToInt()

        // ---- 早期反射：离散脉冲，延迟递增、增益按 RT60 包络衰减 ----
        val earlyRandom = XorShift64(venue.seed)
        for (i in 0 until venue.earlyCount) {
            val jitter = (earlyRandom.nextFloat() - 0.5f) *
                venue.earlySpacingMs * 0.6f
            val delayMs = venue.preDelayMs +
                venue.earlySpacingMs * (i + 1) + jitter
            val frame = (delayMs / 1000f * rate).roundToInt()
            if (frame !in 0 until frames) continue
            val decay = exp(-6.9078f * (delayMs / 1000f) / venue.rt60Seconds)
            val gain = 0.55f * decay * (1f - i.toFloat() /
                (venue.earlyCount + 2f))
            val sign = if (earlyRandom.nextFloat() < 0.5f) -1f else 1f
            // 声像交替偏向两侧（墙面反射来自不同方向）
            val pan = (earlyRandom.nextFloat() * 1.6f - 0.8f)
            val leftGain = sqrt((1f - pan) / 2f)
            val rightGain = sqrt((1f + pan) / 2f)
            out[frame * 2] += sign * gain * leftGain
            out[frame * 2 + 1] += sign * gain * rightGain
        }

        // ---- 晚期混响：去相关噪声 + 移动低通 + 指数衰减包络 ----
        // 扩散声在早期反射之后逐步建立（build-up），避免一上来就糊
        val diffuseStart = preDelayFrames +
            (venue.earlySpacingMs * venue.earlyCount * 0.4f / 1000f * rate)
                .roundToInt()
        val buildUpFrames = (0.06f * rate).roundToInt().coerceAtLeast(1)
        for (channel in 0..1) {
            val random = XorShift64(venue.seed + 0x9E3779B9L * (channel + 1))
            var lowPassState = 0f
            var highPassState = 0f
            val highPassAlpha = 1f - exp(-2f * PI.toFloat() * 90f / rate)
            var lowPassAlpha = 0f
            for (frame in diffuseStart until frames) {
                // 低通截止随时间对数下移（每 256 帧更新一次系数，省算力）
                if ((frame - diffuseStart) % 256 == 0) {
                    val progress = frame.toFloat() / frames
                    val cutoff = exp(
                        ln(venue.dampingStartHz) +
                            (ln(venue.dampingEndHz) -
                                ln(venue.dampingStartHz)) * progress,
                    )
                    lowPassAlpha = 1f - exp(-2f * PI.toFloat() * cutoff / rate)
                }
                val noise = random.nextFloat() * 2f - 1f
                highPassState += highPassAlpha * (noise - highPassState)
                val highPassed = noise - highPassState
                lowPassState += lowPassAlpha * (highPassed - lowPassState)
                val tSeconds = (frame - diffuseStart).toFloat() / rate
                val envelope = exp(-6.9078f * tSeconds / venue.rt60Seconds)
                val buildUp = minOf(
                    1f,
                    (frame - diffuseStart).toFloat() / buildUpFrames,
                )
                out[frame * 2 + channel] +=
                    lowPassState * envelope * buildUp * 1.4f
            }
        }

        // 首 2ms 淡入防脉冲咔哒（预延迟本身已留静音，这里兜底）
        val fadeFrames = minOf(frames, (0.002f * rate).roundToInt())
        for (frame in 0 until fadeFrames) {
            val gain = frame.toFloat() / fadeFrames.coerceAtLeast(1)
            out[frame * 2] *= gain
            out[frame * 2 + 1] *= gain
        }

        normalizePeakInPlace(out, TARGET_PEAK)
        return out
    }

    /** 合成场馆 IR 的 WAV 字节（16 位立体声，可直接喂卷积装载） */
    fun synthWavBytes(
        venue: SynthVenue,
        sampleRate: Int = SYNTH_SAMPLE_RATE,
    ): ByteArray = encodeWav16(
        generateStereo(venue, sampleRate),
        channels = 2,
        sampleRate = sampleRate.coerceIn(8_000, 192_000),
    )

    /** 把交错 float 样本编码为 16 位 PCM WAV（样本先钳到 ±1） */
    fun encodeWav16(
        samples: FloatArray,
        channels: Int,
        sampleRate: Int,
    ): ByteArray {
        val safeChannels = channels.coerceIn(1, 8)
        val dataBytes = samples.size * 2
        val out = ByteArray(44 + dataBytes)
        fun putAscii(offset: Int, text: String) {
            for (i in text.indices) out[offset + i] = text[i].code.toByte()
        }
        fun putU32(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value shr 8) and 0xFF).toByte()
            out[offset + 2] = ((value shr 16) and 0xFF).toByte()
            out[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun putU16(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        putAscii(0, "RIFF")
        putU32(4, 36 + dataBytes)
        putAscii(8, "WAVE")
        putAscii(12, "fmt ")
        putU32(16, 16)
        putU16(20, 1) // PCM
        putU16(22, safeChannels)
        putU32(24, sampleRate)
        putU32(28, sampleRate * safeChannels * 2)
        putU16(32, safeChannels * 2)
        putU16(34, 16)
        putAscii(36, "data")
        putU32(40, dataBytes)
        for (i in samples.indices) {
            val v = if (samples[i].isFinite()) {
                samples[i].coerceIn(-1f, 1f)
            } else {
                0f
            }
            val s = (v * 32767f).roundToInt().coerceIn(-32768, 32767)
            out[44 + i * 2] = (s and 0xFF).toByte()
            out[44 + i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** 导入校验通过的 IR 信息（归一化前峰值如实保留给界面展示） */
    data class WavInfo(
        val channels: Int,
        val sampleRate: Int,
        val frames: Int,
        val durationSeconds: Float,
        val peakDbBefore: Float,
        val rmsDb: Float,
    )

    enum class ImportError {
        TOO_LARGE,
        NOT_WAV,
        UNSUPPORTED_FORMAT,
        UNSUPPORTED_CHANNELS,
        TOO_LONG,
        TOO_SHORT,
        SILENT,
    }

    sealed interface ImportResult {
        data class Success(
            /** 归一化后重编码的 16 位 WAV 字节（存这个） */
            val wavBytes: ByteArray,
            val info: WavInfo,
        ) : ImportResult

        data class Failure(val error: ImportError) : ImportResult
    }

    /**
     * 解析校验 + 归一化一个用户导入的 IR 文件。
     * 时长/格式在解码分配前按 chunk 头判定（大文件不先吃内存）；
     * 全部偏移用 Long 计算，声明长度超过实际字节直接拒绝。
     */
    fun parseAndNormalize(bytes: ByteArray): ImportResult {
        if (bytes.size > MAX_IMPORT_BYTES) {
            return ImportResult.Failure(ImportError.TOO_LARGE)
        }
        if (bytes.size < 44 ||
            !bytes.asciiEquals(0, "RIFF") ||
            !bytes.asciiEquals(8, "WAVE")
        ) {
            return ImportResult.Failure(ImportError.NOT_WAV)
        }

        var format = 0
        var channels = 0
        var sampleRate = 0L
        var bits = 0
        var blockAlign = 0
        var haveFmt = false
        var dataOffset = -1L
        var dataSize = 0L

        var pos = 12L
        val total = bytes.size.toLong()
        while (pos + 8 <= total) {
            val chunkSize = bytes.u32(pos + 4)
            val body = pos + 8
            if (chunkSize > total - body) {
                return ImportResult.Failure(ImportError.NOT_WAV)
            }
            when {
                bytes.asciiEquals(pos.toInt(), "fmt ") -> {
                    if (haveFmt || chunkSize < 16) {
                        return ImportResult.Failure(
                            ImportError.UNSUPPORTED_FORMAT,
                        )
                    }
                    format = bytes.u16(body)
                    channels = bytes.u16(body + 2)
                    sampleRate = bytes.u32(body + 4)
                    blockAlign = bytes.u16(body + 12)
                    bits = bytes.u16(body + 14)
                    if (format == 0xFFFE) {
                        // WAVEFORMATEXTENSIBLE：子格式 GUID 在偏移 24
                        if (chunkSize < 40) {
                            return ImportResult.Failure(
                                ImportError.UNSUPPORTED_FORMAT,
                            )
                        }
                        // 与 wav_reader.h 逐字节同口径：body+28 起 12 字节
                        // 须为标准 GUID 尾巴
                        val guidTail = byteArrayOf(
                            0x00, 0x00, 0x10, 0x00, 0x80.toByte(), 0x00,
                            0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71,
                        )
                        var guidOk = true
                        for (i in guidTail.indices) {
                            if (bytes[(body + 28 + i).toInt()] != guidTail[i]) {
                                guidOk = false
                            }
                        }
                        if (!guidOk) {
                            return ImportResult.Failure(
                                ImportError.UNSUPPORTED_FORMAT,
                            )
                        }
                        format = bytes.u16(body + 24)
                    }
                    if (format != 1 && format != 3) {
                        return ImportResult.Failure(
                            ImportError.UNSUPPORTED_FORMAT,
                        )
                    }
                    haveFmt = true
                }
                bytes.asciiEquals(pos.toInt(), "data") -> {
                    if (dataOffset >= 0) {
                        return ImportResult.Failure(ImportError.NOT_WAV)
                    }
                    dataOffset = body
                    dataSize = chunkSize
                }
            }
            val next = body + chunkSize + (chunkSize and 1)
            if (next <= pos) {
                return ImportResult.Failure(ImportError.NOT_WAV)
            }
            pos = next
        }

        if (!haveFmt || dataOffset < 0 || dataSize <= 0L) {
            return ImportResult.Failure(ImportError.NOT_WAV)
        }
        if (channels != 1 && channels != 2 && channels != 4) {
            return ImportResult.Failure(ImportError.UNSUPPORTED_CHANNELS)
        }
        if (sampleRate < 8_000 || sampleRate > 192_000) {
            return ImportResult.Failure(ImportError.UNSUPPORTED_FORMAT)
        }
        val bitsOk = if (format == 3) {
            bits == 32
        } else {
            bits == 8 || bits == 16 || bits == 24 || bits == 32
        }
        if (!bitsOk) {
            return ImportResult.Failure(ImportError.UNSUPPORTED_FORMAT)
        }
        val bytesPerSample = bits / 8
        val frameBytes = bytesPerSample * channels
        if (blockAlign != 0 && blockAlign != frameBytes) {
            return ImportResult.Failure(ImportError.UNSUPPORTED_FORMAT)
        }
        val frames = dataSize / frameBytes
        if (frames <= 0) {
            return ImportResult.Failure(ImportError.NOT_WAV)
        }
        val durationSeconds = frames.toFloat() / sampleRate
        if (durationSeconds > MAX_DURATION_SECONDS) {
            return ImportResult.Failure(ImportError.TOO_LONG)
        }
        if (durationSeconds < MIN_DURATION_SECONDS) {
            return ImportResult.Failure(ImportError.TOO_SHORT)
        }

        // ---- 解码（时长已封顶，分配有界：4s×192k×4ch float ≈ 12MB）----
        val count = (frames * channels).toInt()
        val samples = FloatArray(count)
        var offset = dataOffset.toInt()
        var peak = 0f
        var energy = 0.0
        for (i in 0 until count) {
            val value = when {
                format == 3 -> {
                    val bits32 = bytes.u32(offset.toLong()).toInt()
                    val f = Float.fromBits(bits32)
                    if (f.isFinite()) f else 0f
                }
                bits == 8 -> ((bytes[offset].toInt() and 0xFF) - 128) / 128f
                bits == 16 -> bytes.i16(offset) / 32768f
                bits == 24 -> {
                    val v = (bytes[offset].toInt() and 0xFF) or
                        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                        (bytes[offset + 2].toInt() shl 16)
                    v / 8388608f
                }
                else -> bytes.i32(offset) / 2147483648f
            }
            samples[i] = value
            val a = abs(value)
            if (a > peak) peak = a
            energy += value.toDouble() * value
            offset += bytesPerSample
        }
        val peakDb = amplitudeToDb(peak)
        if (peakDb < MIN_PEAK_DB) {
            return ImportResult.Failure(ImportError.SILENT)
        }
        val rmsDb = amplitudeToDb(sqrt(energy / count).toFloat())
        normalizePeakInPlace(samples, TARGET_PEAK)
        return ImportResult.Success(
            wavBytes = encodeWav16(samples, channels, sampleRate.toInt()),
            info = WavInfo(
                channels = channels,
                sampleRate = sampleRate.toInt(),
                frames = frames.toInt(),
                durationSeconds = durationSeconds,
                peakDbBefore = peakDb,
                rmsDb = rmsDb,
            ),
        )
    }

    private fun normalizePeakInPlace(samples: FloatArray, targetPeak: Float) {
        var peak = 0f
        for (v in samples) {
            if (v.isFinite() && abs(v) > peak) peak = abs(v)
        }
        if (peak <= 0f) return
        val gain = targetPeak / peak
        for (i in samples.indices) {
            samples[i] = if (samples[i].isFinite()) {
                samples[i] * gain
            } else {
                0f
            }
        }
    }

    private fun amplitudeToDb(amplitude: Float): Float =
        if (amplitude.isFinite() && amplitude > 0f) {
            (20.0 * log10(amplitude.toDouble())).toFloat()
        } else {
            -120f
        }

    private fun ByteArray.asciiEquals(offset: Int, text: String): Boolean {
        if (offset < 0 || offset + text.length > size) return false
        for (i in text.indices) {
            if (this[offset + i] != text[i].code.toByte()) return false
        }
        return true
    }

    private fun ByteArray.u16(offset: Long): Int {
        val o = offset.toInt()
        return (this[o].toInt() and 0xFF) or
            ((this[o + 1].toInt() and 0xFF) shl 8)
    }

    private fun ByteArray.i16(offset: Int): Int {
        val v = (this[offset].toInt() and 0xFF) or
            (this[offset + 1].toInt() shl 8)
        return v
    }

    private fun ByteArray.u32(offset: Long): Long {
        val o = offset.toInt()
        return (this[o].toLong() and 0xFF) or
            ((this[o + 1].toLong() and 0xFF) shl 8) or
            ((this[o + 2].toLong() and 0xFF) shl 16) or
            ((this[o + 3].toLong() and 0xFF) shl 24)
    }

    private fun ByteArray.i32(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8) or
            ((this[offset + 2].toInt() and 0xFF) shl 16) or
            (this[offset + 3].toInt() shl 24)

    /** 确定性 PRNG（xorshift64*）：同种子同序列，合成 IR 可复现 */
    private class XorShift64(seed: Long) {
        private var state: Long = if (seed != 0L) seed else 0x2545F4914F6CDD1DL

        fun nextFloat(): Float {
            var x = state
            x = x xor (x ushr 12)
            x = x xor (x shl 25)
            x = x xor (x ushr 27)
            state = x
            val value = x * 0x2545F4914F6CDD1DL
            // 取高 24 位映射到 [0,1)
            return ((value ushr 40) and 0xFFFFFFL).toFloat() / 16777216f
        }
    }

    // 供界面/单测参考的衰减包络：t=RT60 时 -60dB
    internal fun decayEnvelope(tSeconds: Float, rt60Seconds: Float): Float =
        if (rt60Seconds > 0f) {
            exp(-6.9078f * tSeconds / rt60Seconds)
        } else {
            0f
        }
}
