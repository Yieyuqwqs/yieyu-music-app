package com.yieyu.core.nativebridge

/** 歌词情绪曲线融合（内核 dsp/emotion_curve.h） */
object NativeEmotionCurve {
    init { NativeBindTable.ensure() }

    data class Climax(val startSegment: Int, val endSegment: Int, val peakSegment: Int)

    data class Curve(
        /** 每段情绪强度 0..1 */
        val intensity: FloatArray,
        /** 每段情绪色彩 -1..1（正明亮负低沉） */
        val mood: FloatArray,
        val climaxes: List<Climax>,
        /** 有真实音频能量的段占比 0..1（界面如实标注覆盖） */
        val energyCoverage: Float,
    )

    /** [valence]/[arousal]/[energy] 等长分段输入；
     * energy<0 = 该段未知。so 不可用/输入非法返回 null，界面如实标注，不画假曲线。 */
    fun compute(
        valence: FloatArray,
        arousal: FloatArray,
        energy: FloatArray,
        bpm: Float,
    ): Curve? {
        val count = valence.size
        return (NativeAudioBridge.isUsable && count >= 2 &&
            arousal.size >= count && energy.size >= count)
            .whenValid(null) {
                try {
                    val intensity = FloatArray(count)
                    val mood = FloatArray(count)
                    val climaxRaw = IntArray(MAX_CLIMAXES * 3)
                    val meta = FloatArray(2)
                    val written = nativeCompute(
                        valence, arousal, energy, bpm, intensity, mood, climaxRaw, meta,
                    )
                    written.takeIf { it >= 0 }?.let { countWritten ->
                        val climaxes = (0 until countWritten).map { i ->
                            Climax(climaxRaw[i * 3], climaxRaw[i * 3 + 1], climaxRaw[i * 3 + 2])
                        }
                        Curve(intensity, mood, climaxes, meta[0])
                    }
                } catch (e: LinkageError) {
                    null
                }
            }
    }

    private const val MAX_CLIMAXES = 16

    private external fun nativeCompute(
        valence: FloatArray,
        arousal: FloatArray,
        energy: FloatArray,
        bpm: Float,
        intensityOut: FloatArray,
        moodOut: FloatArray,
        climaxOut: IntArray,
        metaOut: FloatArray,
    ): Int
}
