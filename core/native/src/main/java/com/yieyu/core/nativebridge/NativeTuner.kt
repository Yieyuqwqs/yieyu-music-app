package com.yieyu.core.nativebridge

/** 调音器音高检测（YIN，内核 dsp/tuner.h）；无音高 hz=0 如实报 */
object NativeTuner {
    init { NativeBindTable.ensure() }

    data class Pitch(val hz: Float, val clarity: Float, val rms: Float) {
        val voiced: Boolean get() = hz > 0f
    }

    /** 测一帧单声道 float PCM；so 不可用返回 null（界面标注不可用） */
    fun detect(samples: FloatArray, sampleRate: Int): Pitch? =
        (NativeAudioBridge.isUsable && samples.isNotEmpty() && sampleRate > 0)
            .whenValid(null) {
                try {
                    val out = FloatArray(3)
                    nativeDetect(samples, sampleRate, out)
                    Pitch(out[0], out[1], out[2])
                } catch (e: LinkageError) {
                    null
                }
            }

    private external fun nativeDetect(samples: FloatArray, sampleRate: Int, out: FloatArray)
}
