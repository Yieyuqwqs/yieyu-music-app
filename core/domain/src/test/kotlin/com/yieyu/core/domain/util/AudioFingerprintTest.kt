package com.yieyu.core.domain.util

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音频指纹单测：合成音乐（和弦垫+旋律+贝斯+踩镲噪声，有起音衰减包络）
 * 验证同源不同码率式退化的匹配与异曲区分。
 *
 * 期望区间来自主机 numpy 原型（镜像同一算法）实测：同源 MP3 式退化
 * 相似度约 0.83、严苛退化约 0.76、0.3s 偏移约 0.96；异曲约 0.51、
 * 同调同节奏不同旋律约 0.65。断言只卡阈值两侧留足余量，不卡具体数值。
 */
class AudioFingerprintTest {

    private val sampleRate = AudioFingerprint.SAMPLE_RATE

    /** 合成一首「歌」：seed 决定调性/节奏/进行/旋律，结构同主机原型 */
    private fun synth(seed: Int, durationSec: Int = 20): FloatArray {
        val random = Random(seed)
        val root = listOf(110.0, 98.0, 130.8, 87.3)[seed % 4]
        val tempo = listOf(0.5, 0.42, 0.58, 0.47)[seed % 4]
        val progression = if (seed % 2 == 0) listOf(0, 5, 3, 4) else listOf(0, 3, 5, 4)
        val scale = listOf(0, 2, 4, 7, 9, 12, 14, 16)
        val noteCount = (durationSec / tempo).toInt()
        val melody = List(noteCount + 2) { scale[random.nextInt(scale.size)] }
        val out = FloatArray(durationSec * sampleRate)
        fun addTone(freq: Double, startSec: Double, lengthSec: Double, amp: Double, decay: Double) {
            val from = (startSec * sampleRate).toInt()
            val until = minOf(out.size, ((startSec + lengthSec) * sampleRate).toInt())
            for (i in from until until) {
                val t = i.toDouble() / sampleRate
                val local = t - startSec
                if (local < 0) continue
                out[i] += (amp * sin(2 * PI * freq * t) * exp(-local * decay)).toFloat()
            }
        }
        for (n in 0 until noteCount) {
            val start = n * tempo
            val chord = progression[(n / 4) % 4]
            for ((j, semi) in listOf(0, 4, 7).withIndex()) {
                val freq = root * Math.pow(2.0, (chord + semi) / 12.0)
                addTone(freq, start + j * 0.03, tempo * 4, 0.10, 1.2)
                addTone(freq * 2, start + j * 0.03, tempo * 4, 0.04, 1.2)
            }
            val melodyFreq = root * 4 * Math.pow(2.0, melody[n] / 12.0)
            addTone(melodyFreq, start, tempo, 0.28, 4.0)
            addTone(melodyFreq * 2, start, tempo, 0.10, 4.0)
            addTone(melodyFreq * 3, start, tempo, 0.04, 4.0)
            val bassFreq = root / 2 * Math.pow(2.0, chord / 12.0)
            addTone(bassFreq, start, tempo, 0.30, 6.0)
            // 踩镲：反拍噪声爆发
            val hatFrom = ((start + tempo / 2) * sampleRate).toInt()
            val hatUntil = minOf(out.size, hatFrom + (0.05 * sampleRate).toInt())
            for (i in hatFrom until hatUntil) {
                val local = i.toDouble() / sampleRate - start - tempo / 2
                out[i] += (0.08 * random.nextDouble(-1.0, 1.0) * exp(-local * 80)).toFloat()
            }
        }
        return out
    }

    /** 16 秒取样窗口（与解码层约定一致的量级） */
    private fun window(pcm: FloatArray, startSec: Double = 2.0): FloatArray =
        pcm.copyOfRange(
            (startSec * sampleRate).toInt(),
            ((startSec + AudioFingerprint.WINDOW_SECONDS) * sampleRate).toInt(),
        )

    /** 码率退化模拟：一阶低通 + 噪声 + 增益 + 量化 */
    private fun degrade(
        pcm: FloatArray,
        lowpass: Double,
        noiseSigma: Double,
        gain: Double,
        quantize: Int = 0,
    ): FloatArray {
        val random = Random(99)
        val out = FloatArray(pcm.size)
        var acc = 0.0
        for (i in pcm.indices) {
            acc += lowpass * (pcm[i] - acc)
            var x = acc * gain + random.nextDouble(-1.0, 1.0) * noiseSigma
            if (quantize > 0) x = Math.round(x * quantize) / quantize.toDouble()
            out[i] = x.coerceIn(-1.0, 1.0).toFloat()
        }
        return out
    }

    @Test
    fun sameSource_differentBitrate_matches() {
        val song = synth(1)
        val reference = AudioFingerprint.compute(window(song), sampleRate)
        assertTrue(reference.isNotEmpty())
        val mp3Like = AudioFingerprint.compute(
            window(degrade(song, lowpass = 0.85, noiseSigma = 0.003, gain = 0.7)),
            sampleRate,
        )
        val harsh = AudioFingerprint.compute(
            window(degrade(song, lowpass = 0.5, noiseSigma = 0.01, gain = 1.2, quantize = 256)),
            sampleRate,
        )
        assertTrue(
            "MP3 式退化应判同源",
            AudioFingerprint.similarity(reference, mp3Like) >=
                AudioFingerprint.MATCH_THRESHOLD,
        )
        assertTrue(
            "严苛退化应判同源",
            AudioFingerprint.similarity(reference, harsh) >=
                AudioFingerprint.MATCH_THRESHOLD,
        )
    }

    @Test
    fun sameSource_timeShiftAndWindowOffset_matches() {
        val song = synth(1)
        val reference = AudioFingerprint.compute(window(song), sampleRate)
        val shifted = FloatArray((0.3 * sampleRate).toInt()) + song
        assertTrue(
            AudioFingerprint.similarity(
                reference,
                AudioFingerprint.compute(window(shifted), sampleRate),
            ) >= AudioFingerprint.MATCH_THRESHOLD,
        )
        assertTrue(
            AudioFingerprint.similarity(
                reference,
                AudioFingerprint.compute(window(song, startSec = 2.5), sampleRate),
            ) >= AudioFingerprint.MATCH_THRESHOLD,
        )
    }

    @Test
    fun differentSongs_doNotMatch() {
        val reference = AudioFingerprint.compute(window(synth(1)), sampleRate)
        for (seed in listOf(2, 3, 5)) {
            val other = AudioFingerprint.compute(window(synth(seed)), sampleRate)
            assertTrue(
                "异曲 seed=$seed 不应判同源",
                AudioFingerprint.similarity(reference, other) <
                    AudioFingerprint.MATCH_THRESHOLD,
            )
        }
    }

    @Test
    fun groupDuplicates_groupsSameSourceOnly() {
        val song = synth(1)
        val entries = listOf(
            AudioFingerprint.Entry(
                "flac", 240_000,
                AudioFingerprint.compute(window(song), sampleRate),
            ),
            AudioFingerprint.Entry(
                "mp3", 240_400,
                AudioFingerprint.compute(
                    window(degrade(song, 0.85, 0.003, 0.7)), sampleRate,
                ),
            ),
            AudioFingerprint.Entry(
                "other", 240_000,
                AudioFingerprint.compute(window(synth(2)), sampleRate),
            ),
            // 同源但时长差超容差：预筛挡住，不分组（如加长版）
            AudioFingerprint.Entry(
                "long-version", 300_000,
                AudioFingerprint.compute(window(song), sampleRate),
            ),
        )
        val groups = AudioFingerprint.groupDuplicates(entries)
        assertEquals(1, groups.size)
        assertEquals(listOf("flac", "mp3"), groups[0].map { it.id })
    }

    @Test
    fun tooShortOrEmpty_noFingerprintNoMatch() {
        assertTrue(AudioFingerprint.compute(FloatArray(100), sampleRate).isEmpty())
        assertTrue(AudioFingerprint.compute(FloatArray(0), sampleRate).isEmpty())
        assertEquals(
            0f,
            AudioFingerprint.similarity(IntArray(0), IntArray(10)),
            0f,
        )
    }

    @Test
    fun resampledInput_stillMatches() {
        // 44.1k 输入（解码层常见采样率）与 11025 参考应判同源
        val song = synth(1)
        val reference = AudioFingerprint.compute(window(song), sampleRate)
        val upsampled = FloatArray(window(song).size * 4)
        val source = window(song)
        for (i in upsampled.indices) {
            upsampled[i] = source[minOf(source.size - 1, i / 4)]
        }
        val from44k = AudioFingerprint.compute(upsampled, sampleRate * 4)
        assertTrue(
            AudioFingerprint.similarity(reference, from44k) >=
                AudioFingerprint.MATCH_THRESHOLD,
        )
    }
}
