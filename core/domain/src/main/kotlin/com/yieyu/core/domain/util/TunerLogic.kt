package com.yieyu.core.domain.util

import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 调音器纯逻辑（可单测）：Hz ↔ 音名/音分换算、常用乐器弦目标、
 * 节拍器拍号/重音模式。音高检测本身在 C++ YIN 内核
 * （dsp/tuner.h），这里只做乐理换算，不重复检测。
 */
object TunerLogic {

    val NOTE_NAMES = listOf(
        "C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B",
    )

    /** A4 基准可调范围（古乐 415 / 标准 440 / 乐团 442-446） */
    val A4_RANGE = 415f..466f
    const val DEFAULT_A4 = 440f

    data class NoteReading(
        /** 最近半音的 MIDI 号（69=A4） */
        val midi: Int,
        val noteName: String,
        /** 偏离最近半音的音分 -50..+50（正=偏高） */
        val cents: Float,
        /** 最近半音的标准频率（按当前 A4） */
        val targetHz: Float,
    ) {
        /** ±5 音分内算调准（人耳与弦乐实际精度） */
        val inTune: Boolean get() = kotlin.math.abs(cents) <= 5f
    }

    fun hzToMidi(hz: Float, a4Hz: Float = DEFAULT_A4): Float =
        69f + 12f * log2(hz / a4Hz)

    fun midiToHz(midi: Float, a4Hz: Float = DEFAULT_A4): Float =
        a4Hz * 2f.pow((midi - 69f) / 12f)

    fun noteName(midi: Int): String =
        "${NOTE_NAMES[((midi % 12) + 12) % 12]}${midi / 12 - 1}"

    /** Hz → 最近音名 + 音分；hz<=0 返回 null（无音高不编） */
    fun reading(hz: Float, a4Hz: Float = DEFAULT_A4): NoteReading? {
        if (hz <= 0f || !hz.isFinite() || a4Hz <= 0f) return null
        val midiFloat = hzToMidi(hz, a4Hz)
        val midi = midiFloat.roundToInt()
        return NoteReading(
            midi = midi,
            noteName = noteName(midi),
            cents = (midiFloat - midi) * 100f,
            targetHz = midiToHz(midi.toFloat(), a4Hz),
        )
    }

    /** 一根弦的目标：名字 + MIDI 号（频率按 A4 换算，不写死 440） */
    data class StringTarget(val label: String, val midi: Int) {
        fun hz(a4Hz: Float = DEFAULT_A4): Float = midiToHz(midi.toFloat(), a4Hz)
    }

    data class Instrument(val label: String, val strings: List<StringTarget>)

    /** 常用乐器标准定弦（低→高）；半音/全音降调靠 A4 与目标音分读数 */
    val INSTRUMENTS: List<Instrument> = listOf(
        Instrument(
            "吉他标准调弦",
            listOf(
                StringTarget("6弦 E2", 40), StringTarget("5弦 A2", 45),
                StringTarget("4弦 D3", 50), StringTarget("3弦 G3", 55),
                StringTarget("2弦 B3", 59), StringTarget("1弦 E4", 64),
            ),
        ),
        Instrument(
            "尤克里里",
            listOf(
                StringTarget("4弦 G4", 67), StringTarget("3弦 C4", 60),
                StringTarget("2弦 E4", 64), StringTarget("1弦 A4", 69),
            ),
        ),
        Instrument(
            "贝斯",
            listOf(
                StringTarget("4弦 E1", 28), StringTarget("3弦 A1", 33),
                StringTarget("2弦 D2", 38), StringTarget("1弦 G2", 43),
            ),
        ),
        Instrument(
            "小提琴",
            listOf(
                StringTarget("4弦 G3", 55), StringTarget("3弦 D4", 62),
                StringTarget("2弦 A4", 69), StringTarget("1弦 E5", 76),
            ),
        ),
    )

    /**
     * 在乐器弦里找与实测 Hz 最接近的目标弦（自动认弦）；
     * 差超过 3 个半音不认（不是这把乐器的弦，如实不匹配）。
     */
    fun nearestString(
        instrument: Instrument,
        hz: Float,
        a4Hz: Float = DEFAULT_A4,
    ): StringTarget? {
        if (hz <= 0f || !hz.isFinite()) return null
        val midi = hzToMidi(hz, a4Hz)
        val nearest = instrument.strings.minByOrNull { kotlin.math.abs(it.midi - midi) }
            ?: return null
        return nearest.takeIf { kotlin.math.abs(it.midi - midi) <= 3f }
    }

    /** 相对目标弦的音分差（正=偏高要松弦） */
    fun centsToTarget(hz: Float, target: StringTarget, a4Hz: Float = DEFAULT_A4): Float =
        (hzToMidi(hz, a4Hz) - target.midi) * 100f

    // ------------------------------------------------------------ 节拍器

    /** 常用拍号：每小节拍数 + 显示名；重音默认第一拍 */
    data class TimeSignature(val beatsPerBar: Int, val label: String) {
        val accentMask: Int get() = 1
    }

    val TIME_SIGNATURES: List<TimeSignature> = listOf(
        TimeSignature(2, "2/4"),
        TimeSignature(3, "3/4"),
        TimeSignature(4, "4/4"),
        TimeSignature(6, "6/8"),
        TimeSignature(5, "5/4"),
        TimeSignature(7, "7/8"),
    )

    /** 6/8 的重音在第 1、4 拍（两个三拍组），其余拍号只重第一拍 */
    fun accentMask(beatsPerBar: Int): Int = when (beatsPerBar) {
        6 -> 0b001001
        else -> 1
    }

    /** BPM 速度术语（界面副标题） */
    fun tempoMarking(bpm: Float): String = when {
        bpm < 60f -> "Largo 广板"
        bpm < 76f -> "Adagio 柔板"
        bpm < 108f -> "Andante 行板"
        bpm < 120f -> "Moderato 中板"
        bpm < 156f -> "Allegro 快板"
        bpm < 176f -> "Vivace 活板"
        else -> "Presto 急板"
    }

    /** 点按测速：最近几次点按间隔的中位数 → BPM；点数不足返回 null */
    fun tapTempoBpm(tapTimesMs: List<Long>): Float? {
        if (tapTimesMs.size < 3) return null
        val intervals = tapTimesMs.zipWithNext { a, b -> b - a }
            .filter { it in 200L..2000L }
        if (intervals.size < 2) return null
        val sorted = intervals.sorted()
        val median = sorted[sorted.size / 2].toFloat()
        return (60_000f / median).coerceIn(30f, 300f)
    }
}
