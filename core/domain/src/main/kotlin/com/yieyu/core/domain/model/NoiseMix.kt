package com.yieyu.core.domain.model

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * 混音底噪种类：全部本地实时合成，零素材文件。
 * 雨声是合成近似（低通噪声底 + 稀疏水滴 ping），界面如实标「合成」，
 * 不冒充录音素材。
 */
enum class NoiseMixKind(val label: String) {
    WHITE("白噪音"),
    PINK("粉噪音"),
    BROWN("棕噪音"),
    RAIN("雨声（合成）"),
    ;

    companion object {
        fun fromName(name: String?): NoiseMixKind =
            entries.firstOrNull { it.name == name } ?: PINK
    }
}

/**
 * 白噪音混音设置：播放音乐时叠加一层合成底噪。
 * [volume] 是底噪自己的音量 0..1（与音乐主增益独立）；
 * 0 = 听不见但开关还开着（静音靠音量 0，不碰增益契约）。
 */
data class NoiseMixSettings(
    val enabled: Boolean = false,
    val kind: NoiseMixKind = NoiseMixKind.PINK,
    val volume: Float = DEFAULT_VOLUME,
) {
    fun normalized(): NoiseMixSettings = copy(
        volume = if (volume.isFinite()) volume.coerceIn(0f, 1f) else DEFAULT_VOLUME,
    )

    companion object {
        const val DEFAULT_VOLUME = 0.3f
    }
}

/** 设置落盘/备份编解码：一行 `enabled;kind;volume`，坏数据回默认 */
object NoiseMixCodec {

    fun encode(settings: NoiseMixSettings): String {
        val s = settings.normalized()
        return "${if (s.enabled) 1 else 0};${s.kind.name};${s.volume}"
    }

    fun decode(raw: String?): NoiseMixSettings {
        if (raw.isNullOrBlank()) return NoiseMixSettings()
        val parts = raw.split(';')
        if (parts.size != 3) return NoiseMixSettings()
        return NoiseMixSettings(
            enabled = parts[0] == "1",
            kind = NoiseMixKind.fromName(parts[1]),
            volume = parts[2].toFloatOrNull() ?: NoiseMixSettings.DEFAULT_VOLUME,
        ).normalized()
    }
}

/**
 * 合成底噪发生器（纯逻辑，可单测）：逐样本产出 [-1, 1] 附近的浮点。
 *
 * - 白：均匀白噪（平坦）
 * - 粉：Paul Kellet 滤波（与专注噪声同一套系数，听感柔和）
 * - 棕：积分泄漏（低频厚，像远处海浪）
 * - 雨：白噪过一阶低通做雨幕底 + 随机稀疏水滴（衰减正弦 ping，
 *   频率随机 1200–3200Hz）+ 缓慢起伏调制。合成近似，不是录音。
 *
 * 种子固定时输出确定（单测可复现）；正式播放传随机种子。
 * 状态只有几个 Double，内存可忽略；逐样本计算量小，不掉帧。
 */
class NoiseSynth(
    private val kind: NoiseMixKind,
    seed: Long,
    private val sampleRate: Int = 44_100,
) {
    private val random = Random(seed)

    // 粉噪音滤波状态（Paul Kellet）
    private var b0 = 0.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var b3 = 0.0
    private var b4 = 0.0
    private var b5 = 0.0
    private var b6 = 0.0

    // 棕噪音积分状态
    private var brown = 0.0

    // 雨：低通状态 + 起伏相位 + 当前水滴
    private var rainLow = 0.0
    private var swellPhase = 0.0
    private var dropPhase = 0.0
    private var dropFreqHz = 0.0
    private var dropAmp = 0.0
    private var samplesUntilDrop = 0

    /** 下一个样本，钳在 [-1, 1] */
    fun nextSample(): Float {
        val white = random.nextDouble() * 2.0 - 1.0
        val sample = when (kind) {
            NoiseMixKind.WHITE -> white * 0.6
            NoiseMixKind.PINK -> {
                b0 = 0.99886 * b0 + white * 0.0555179
                b1 = 0.99332 * b1 + white * 0.0750759
                b2 = 0.96900 * b2 + white * 0.1538520
                b3 = 0.86650 * b3 + white * 0.3104856
                b4 = 0.55000 * b4 + white * 0.5329522
                b5 = -0.7616 * b5 - white * 0.0168980
                val pink = b0 + b1 + b2 + b3 + b4 + b5 + b6 + white * 0.5362
                b6 = white * 0.115926
                pink * 0.11
            }
            NoiseMixKind.BROWN -> {
                brown = (brown + 0.02 * white) / 1.02
                brown * 3.5
            }
            NoiseMixKind.RAIN -> rainSample(white)
        }
        return sample.coerceIn(-1.0, 1.0).toFloat()
    }

    private fun rainSample(white: Double): Double {
        // 雨幕底：低通把高频嘶声压下去，留中低频的「哗哗」主体
        rainLow += RAIN_LOWPASS * (white - rainLow)
        // 缓慢起伏（约 0.07Hz）：雨势一阵一阵，不是一堵死墙
        swellPhase += 2.0 * PI * 0.07 / sampleRate
        if (swellPhase > 2.0 * PI) swellPhase -= 2.0 * PI
        val swell = 0.85 + 0.15 * sin(swellPhase)
        val bed = rainLow * 2.4 * swell

        // 水滴：随机间隔触发一个衰减 ping；同一时刻只留一滴，
        // 密度克制（平均约每 0.4 秒一滴），不做成打击乐
        if (samplesUntilDrop-- <= 0) {
            dropFreqHz = 1_200.0 + random.nextDouble() * 2_000.0
            dropAmp = 0.25 + random.nextDouble() * 0.35
            dropPhase = 0.0
            samplesUntilDrop =
                (sampleRate * (0.1 + random.nextDouble() * 0.6)).toInt()
        }
        var drop = 0.0
        if (dropAmp > 0.001) {
            dropPhase += 2.0 * PI * dropFreqHz / sampleRate
            drop = sin(dropPhase) * dropAmp
            // 约 60ms 衰减到零（指数衰减，逐样本乘系数）
            dropAmp *= DROP_DECAY
        }
        return bed + drop
    }

    private companion object {
        const val RAIN_LOWPASS = 0.18

        /** 44.1kHz 下 exp(-1/(0.06*44100)) ≈ 0.99962 */
        const val DROP_DECAY = 0.99962
    }
}
