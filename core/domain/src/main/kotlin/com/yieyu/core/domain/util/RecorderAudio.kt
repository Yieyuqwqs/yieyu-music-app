package com.yieyu.core.domain.util

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 高清录音机的纯逻辑：WAV 头、电平表、文件命名/时长折算。
 * 采集与写盘在 app 层（AudioRecord），这里只放可单测的数学与格式。
 */
object RecorderAudio {

    /** 录音采样率：48kHz（多数手机麦克风原生率，避免 HAL 重采样） */
    const val SAMPLE_RATE = 48_000
    const val BITS_PER_SAMPLE = 16

    /** 电平表下限 dBFS：低于此按静音画 */
    const val METER_FLOOR_DB = -60f

    /**
     * 一块 PCM16 的峰值/RMS 电平（dBFS）。
     * 峰值到 -1dB 以上算接近削波，界面标红提醒离远点/小声点。
     */
    data class Level(val peakDb: Float, val rmsDb: Float) {
        val clipping: Boolean get() = peakDb >= -1f

        /** 电平条填充比例 0..1（按峰值，[METER_FLOOR_DB]..0 线性映射） */
        val meterFraction: Float
            get() = ((peakDb - METER_FLOOR_DB) / -METER_FLOOR_DB).coerceIn(0f, 1f)
    }

    val SILENCE = Level(METER_FLOOR_DB, METER_FLOOR_DB)

    fun levelOf(samples: ShortArray, count: Int): Level {
        if (count <= 0) return SILENCE
        var peak = 0
        var sumSquares = 0.0
        for (i in 0 until count) {
            val value = samples[i].toInt()
            val magnitude = if (value == Short.MIN_VALUE.toInt()) {
                32768
            } else {
                kotlin.math.abs(value)
            }
            if (magnitude > peak) peak = magnitude
            sumSquares += value.toDouble() * value
        }
        val peakDb = dbfs(peak / 32768.0)
        val rmsDb = dbfs(sqrt(sumSquares / count) / 32768.0)
        return Level(peakDb, rmsDb)
    }

    private fun dbfs(ratio: Double): Float =
        if (ratio <= 0.0) METER_FLOOR_DB
        else (20.0 * log10(ratio)).toFloat().coerceIn(METER_FLOOR_DB, 0f)

    /** 峰值保持衰减：每 tick 向当前峰值回落（电平表不闪烁的通例） */
    fun decayPeak(heldDb: Float, currentDb: Float, decayDbPerTick: Float = 1.5f): Float =
        maxOf(currentDb, heldDb - decayDbPerTick).coerceAtLeast(METER_FLOOR_DB)

    /**
     * WAV（RIFF PCM16）44 字节头。dataSize 先写 0 占位，
     * 录完用 [patchWavSizes] 回填——流式写盘时总长未知。
     */
    fun wavHeader(sampleRate: Int, channels: Int, dataBytes: Long): ByteArray {
        val header = ByteArray(44)
        fun ascii(offset: Int, text: String) {
            text.forEachIndexed { i, char -> header[offset + i] = char.code.toByte() }
        }
        fun u32(offset: Int, value: Long) {
            for (i in 0 until 4) header[offset + i] = (value ushr (8 * i)).toByte()
        }
        fun u16(offset: Int, value: Int) {
            header[offset] = value.toByte()
            header[offset + 1] = (value ushr 8).toByte()
        }
        val byteRate = sampleRate * channels * BITS_PER_SAMPLE / 8
        val blockAlign = channels * BITS_PER_SAMPLE / 8
        ascii(0, "RIFF")
        u32(4, 36 + dataBytes)
        ascii(8, "WAVE")
        ascii(12, "fmt ")
        u32(16, 16)
        u16(20, 1) // PCM
        u16(22, channels)
        u32(24, sampleRate.toLong())
        u32(28, byteRate.toLong())
        u16(32, blockAlign)
        u16(34, BITS_PER_SAMPLE)
        ascii(36, "data")
        u32(40, dataBytes)
        return header
    }

    /** 录完回填 RIFF/data 两个尺寸字段（返回要写的偏移→4 字节小端） */
    fun wavSizePatches(dataBytes: Long): List<Pair<Int, ByteArray>> = listOf(
        4 to littleEndian32(36 + dataBytes),
        40 to littleEndian32(dataBytes),
    )

    private fun littleEndian32(value: Long): ByteArray =
        ByteArray(4) { i -> (value ushr (8 * i)).toByte() }

    /** 从 WAV 头字节解析时长（录音列表用）；不是 WAV 返回 null */
    fun wavDurationMs(header: ByteArray, fileBytes: Long): Long? {
        if (header.size < 44) return null
        if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return null
        }
        val byteRate = (0 until 4).fold(0L) { acc, i ->
            acc or ((header[28 + i].toLong() and 0xFF) shl (8 * i))
        }
        if (byteRate <= 0L) return null
        val dataBytes = (fileBytes - 44).coerceAtLeast(0L)
        return dataBytes * 1000L / byteRate
    }

    /**
     * 从 FLAC 头解析时长：STREAMINFO 的采样率 + 总样本数。
     * 总样本为 0（录制中未回填/异常中断）返回 null，界面不编造时长。
     */
    fun flacDurationMs(header: ByteArray): Long? {
        if (header.size < 4 + 4 + FlacEncoder.STREAMINFO_SIZE) return null
        if (String(header, 0, 4, Charsets.US_ASCII) != "fLaC") return null
        var packed = 0L
        for (i in 0 until 8) {
            packed = (packed shl 8) or
                (header[FlacEncoder.TOTAL_SAMPLES_OFFSET + i].toLong() and 0xFF)
        }
        val sampleRate = (packed ushr 44).toInt()
        val totalSamples = packed and ((1L shl 36) - 1)
        if (sampleRate <= 0 || totalSamples <= 0L) return null
        return totalSamples * 1000L / sampleRate
    }

    /** 录音文件名：录音_20261212_013045.wav（本地时间由调用方格式化传入） */
    fun recordingFileName(timestampLabel: String, format: RecordingFormat): String =
        "录音_$timestampLabel.${format.extension}"

    /** 时长文案：1:23 / 1:02:03（录音计时与列表共用） */
    fun formatElapsed(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }
}

/** 录音格式：都是无损；FLAC 体积小，WAV 兼容最广 */
enum class RecordingFormat(
    val label: String,
    val extension: String,
    val mimeType: String,
    val note: String,
) {
    WAV("WAV", "wav", "audio/x-wav", "PCM 原样存，体积最大，兼容最广"),
    FLAC("FLAC", "flac", "audio/flac", "无损压缩，约 WAV 的一半体积"),
}
