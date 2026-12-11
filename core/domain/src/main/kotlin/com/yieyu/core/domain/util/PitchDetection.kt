package com.yieyu.core.domain.util

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 练歌模式的音高检测与打分（纯逻辑，零 Android 依赖，可单测）。
 *
 * 检测：归一化自相关（NSDF 思路的简化版）+ 抛物线插值细化周期，
 * 人声基频范围 65..1200Hz。帧长 2048@44.1k 约 46ms，逐帧 O(n·lag)
 * 约 60 万次乘加，录音线程上远低于实时预算，不掉帧、不占主线程。
 *
 * 打分口径（如实标注，不冒充与原唱旋律对比——本地没有原唱旋律轨）：
 * - 音准分：发声帧偏离最近半音的音分（cents）加权，0 音分满分、
 *   50 音分（两音正中间）零分；
 * - 稳定分：相邻发声帧音高跳变的抖动（颤音幅度内不扣分）；
 * - 发声占比只展示不进总分（间奏/换气不该扣分）。
 * 总分 = 音准 70% + 稳定 30%。发声帧太少时总分为 null（数据不足，
 * 不编分）。
 */
object PitchDetection {

    const val MIN_HZ = 65f
    const val MAX_HZ = 1200f

    /** 发声判定：RMS 低于此（-46dBFS）视为静音/环境声，不测音高 */
    const val MIN_RMS = 0.005f

    /** 自相关峰值低于此视为无明确音高（噪声/气声），不编音高 */
    const val MIN_CLARITY = 0.55f

    val NOTE_NAMES = listOf(
        "C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B",
    )

    data class PitchFrame(
        /** 基频 Hz；null = 本帧无明确音高（静音/噪声） */
        val hz: Float?,
        /** 清晰度 0..1（自相关峰高）；hz=null 时为实测峰高或 0 */
        val clarity: Float,
        /** 本帧 RMS 0..1 */
        val rms: Float,
    ) {
        val voiced: Boolean get() = hz != null

        /** MIDI 音高（69=A4）；无音高为 null */
        val midi: Float? get() = hz?.let { hzToMidi(it) }

        /** 最近半音的音名+八度，如「A4」；无音高为 null */
        val noteName: String?
            get() = midi?.let { m ->
                val nearest = m.roundToInt()
                "${NOTE_NAMES[((nearest % 12) + 12) % 12]}${nearest / 12 - 1}"
            }

        /** 偏离最近半音的音分 -50..+50（正=偏高）；无音高为 null */
        val centsOff: Float?
            get() = midi?.let { m -> (m - m.roundToInt()) * 100f }
    }

    fun hzToMidi(hz: Float): Float = 69f + 12f * log2(hz / 440f)

    fun midiToHz(midi: Float): Float = 440f * 2f.pow((midi - 69f) / 12f)

    /**
     * 测一帧单声道 PCM（-1..1）。[samples] 至少要容纳最低音的两个周期
     * （44.1k 下 65Hz 周期约 678 采样，建议帧长 2048）；太短直接报无音高。
     * 不分配大对象：调用方复用同一帧缓冲即可。
     */
    fun detect(samples: FloatArray, sampleRate: Int): PitchFrame {
        if (sampleRate <= 0 || samples.size < 256) return PitchFrame(null, 0f, 0f)
        var sumSq = 0.0
        var mean = 0.0
        for (s in samples) {
            mean += s
        }
        mean /= samples.size
        for (s in samples) {
            val d = s - mean
            sumSq += d * d
        }
        val rms = sqrt(sumSq / samples.size).toFloat()
        if (rms < MIN_RMS) return PitchFrame(null, 0f, rms)

        val minLag = (sampleRate / MAX_HZ).toInt().coerceAtLeast(2)
        val maxLag = (sampleRate / MIN_HZ).toInt().coerceAtMost(samples.size / 2)
        if (maxLag <= minLag) return PitchFrame(null, 0f, rms)

        // 归一化自相关：r(lag) / sqrt(E_head · E_tail)，与音量无关
        fun nsdf(lag: Int): Float {
            var num = 0.0
            var e1 = 0.0
            var e2 = 0.0
            val n = samples.size - lag
            for (i in 0 until n) {
                val a = samples[i] - mean
                val b = samples[i + lag] - mean
                num += a * b
                e1 += a * a
                e2 += b * b
            }
            val denom = sqrt(e1 * e2)
            return if (denom > 1e-12) (num / denom).toFloat() else 0f
        }

        // 先找全局峰，再往回找第一个达到全局峰 90% 的局部峰：
        // 自相关在周期整数倍处也有高峰，直接取全局峰容易低八度。
        var bestLag = -1
        var bestVal = -1f
        val values = FloatArray(maxLag - minLag + 1)
        for (lag in minLag..maxLag) {
            val v = nsdf(lag)
            values[lag - minLag] = v
            if (v > bestVal) {
                bestVal = v
                bestLag = lag
            }
        }
        if (bestLag < 0 || bestVal < MIN_CLARITY) {
            return PitchFrame(null, bestVal.coerceIn(0f, 1f), rms)
        }
        val threshold = bestVal * 0.9f
        var chosenLag = bestLag
        for (lag in minLag + 1 until bestLag) {
            val v = values[lag - minLag]
            if (v >= threshold &&
                v >= values[lag - minLag - 1] &&
                v >= values[lag - minLag + 1]
            ) {
                chosenLag = lag
                break
            }
        }
        // 抛物线插值细化周期（整数 lag 在高音区一格就是几十音分）
        var refinedLag = chosenLag.toFloat()
        val idx = chosenLag - minLag
        if (idx in 1 until values.lastIndex) {
            val a = values[idx - 1]
            val b = values[idx]
            val c = values[idx + 1]
            val denom = a - 2f * b + c
            if (abs(denom) > 1e-9f) {
                refinedLag += (0.5f * (a - c) / denom).coerceIn(-0.5f, 0.5f)
            }
        }
        if (refinedLag <= 0f) return PitchFrame(null, bestVal, rms)
        val hz = sampleRate / refinedLag
        if (hz !in MIN_HZ * 0.94f..MAX_HZ * 1.06f) {
            return PitchFrame(null, bestVal.coerceIn(0f, 1f), rms)
        }
        return PitchFrame(hz, bestVal.coerceIn(0f, 1f), rms)
    }
}

/**
 * 一次练歌的打分累积器。逐帧喂 [PitchDetection.PitchFrame]，
 * 曲线点（秒, MIDI）供 UI 画跑调曲线；点数封顶防长录音吃内存
 * （超限后隔点抽稀，曲线形状保留、内存恒定）。
 */
class SingingScorer {

    data class CurvePoint(val atSeconds: Float, val midi: Float)

    data class Result(
        /** 总分 0..100；发声帧不足为 null（不编分） */
        val totalScore: Int?,
        /** 音准分 0..100；同上 */
        val intonationScore: Int?,
        /** 稳定分 0..100；同上 */
        val stabilityScore: Int?,
        /** 发声帧占比 0..1（只展示，不进总分） */
        val voicedRatio: Float,
        /** 平均偏离音分（带符号，正=整体偏高）；无发声帧为 null */
        val meanCentsOff: Float?,
        val voicedFrames: Int,
        val totalFrames: Int,
        val curve: List<CurvePoint>,
    )

    private var totalFrames = 0
    private var voicedFrames = 0
    private var intonationSum = 0.0
    private var centsSum = 0.0
    private var jitterSum = 0.0
    private var jitterCount = 0
    private var lastMidi: Float? = null
    private var lastVoicedAtSeconds = -1f
    private val curve = ArrayList<CurvePoint>()

    fun add(frame: PitchDetection.PitchFrame, atSeconds: Float) {
        totalFrames++
        val midi = frame.midi
        val cents = frame.centsOff
        if (midi == null || cents == null) {
            // 断音超过 0.35s 后再发声视为新乐句，跳变不算抖动
            if (atSeconds - lastVoicedAtSeconds > PHRASE_GAP_SECONDS) {
                lastMidi = null
            }
            return
        }
        voicedFrames++
        lastVoicedAtSeconds = atSeconds
        // 音准：0 音分满分，线性降到 50 音分零分；清晰度低的帧降权
        val weight = 0.4 + 0.6 * frame.clarity
        intonationSum += weight * (1.0 - abs(cents) / 50.0).coerceIn(0.0, 1.0)
        centsSum += cents
        lastMidi?.let { prev ->
            // 同乐句内相邻帧跳变：颤音/滑音的正常幅度内不扣，
            // 超出部分计抖动（换音的台阶跳变会被下一帧的稳定抵消大半）
            val jumpSemitones = abs(midi - prev)
            jitterSum += (jumpSemitones - JITTER_FREE_SEMITONES).coerceAtLeast(0f)
            jitterCount++
        }
        lastMidi = midi
        curve.add(CurvePoint(atSeconds, midi))
        if (curve.size > MAX_CURVE_POINTS) {
            // 隔点抽稀：保留形状，内存恒定
            var write = 0
            var read = 0
            while (read < curve.size) {
                curve[write++] = curve[read]
                read += 2
            }
            while (curve.size > write) curve.removeAt(curve.lastIndex)
        }
    }

    fun result(): Result {
        val enough = voicedFrames >= MIN_VOICED_FRAMES
        val intonation = if (enough) {
            // intonationSum 已含清晰度权重，按权重上限归一（权重≤1 时
            // 直接除帧数会把低清晰度帧的满分也打折，属有意：测不准
            // 的帧不该给满分）
            (intonationSum / voicedFrames * 100.0).roundToInt().coerceIn(0, 100)
        } else {
            null
        }
        val stability = if (enough && jitterCount > 0) {
            val meanJitter = jitterSum / jitterCount
            (100.0 - meanJitter * JITTER_PENALTY_PER_SEMITONE)
                .roundToInt().coerceIn(0, 100)
        } else {
            null
        }
        val total = if (intonation != null && stability != null) {
            (intonation * 0.7 + stability * 0.3).roundToInt().coerceIn(0, 100)
        } else {
            intonation
        }
        return Result(
            totalScore = total,
            intonationScore = intonation,
            stabilityScore = stability,
            voicedRatio = if (totalFrames > 0) {
                voicedFrames.toFloat() / totalFrames
            } else {
                0f
            },
            meanCentsOff = if (voicedFrames > 0) {
                (centsSum / voicedFrames).toFloat()
            } else {
                null
            },
            voicedFrames = voicedFrames,
            totalFrames = totalFrames,
            curve = curve.toList(),
        )
    }

    companion object {
        /** 至少约 1 秒发声（帧长约 46ms、步进约 23ms 时约 43 帧）才给分 */
        const val MIN_VOICED_FRAMES = 40
        const val MAX_CURVE_POINTS = 1200
        private const val PHRASE_GAP_SECONDS = 0.35f
        /** 相邻帧跳变在此半音内不算抖动（颤音/正常滑音） */
        private const val JITTER_FREE_SEMITONES = 0.18f
        private const val JITTER_PENALTY_PER_SEMITONE = 55.0
    }
}
