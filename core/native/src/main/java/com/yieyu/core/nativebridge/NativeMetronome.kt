package com.yieyu.core.nativebridge

import java.io.Closeable

/**
 * 节拍器（样本级排程合成，内核 dsp/metronome.h）。
 * 渲染线程连续 [render] 喂 AudioTrack；UI 线程读 [beatState] 闪拍点。
 */
class NativeMetronome(
    val sampleRate: Int,
    val channels: Int = 1,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    data class BeatState(
        /** 小节内拍序 0..beats-1；-1 = 未运行 */
        val beatInBar: Int,
        /** 本拍已走比例 0..1 */
        val phase: Float,
        val totalBeats: Long,
    )

    init {
        if (NativeAudioBridge.isUsable && sampleRate in 8_000..192_000 &&
            channels in 1..2
        ) {
            try {
                guard.install(nativeCreate(sampleRate, channels))
            } catch (e: LinkageError) {
                guard.markFatal(e)
            }
        }
        guard.registerForCleanup(this)
    }

    fun setParams(bpm: Float, beatsPerBar: Int, accentMask: Int, volume: Float): Boolean {
        if (!bpm.isFinite() || !volume.isFinite()) return false
        return guard.withHandle {
            nativeSetParams(
                it,
                bpm.coerceIn(MIN_BPM, MAX_BPM),
                beatsPerBar.coerceIn(1, 12),
                accentMask,
                volume.coerceIn(0f, 1f),
            ) == 1
        } == true
    }

    fun start(): Boolean = guard.withHandle { nativeStart(it) } != null
    fun stop(): Boolean = guard.withHandle { nativeStop(it) } != null

    /** 渲染 [frames] 帧到 [out]（长度须 >= frames*channels）；返回帧数 */
    fun render(out: ShortArray, frames: Int): Int {
        if (frames <= 0 || out.size < frames * channels) return 0
        return guard.withHandle { nativeRender(it, out, frames) } ?: 0
    }

    fun beatState(): BeatState? {
        val out = FloatArray(3)
        val ok = guard.withHandle { nativeBeatState(it, out) } != null
        if (!ok) return null
        return BeatState(out[0].toInt(), out[1], out[2].toLong())
    }

    override fun close() = guard.close()

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeSetParams(
        handle: Long, bpm: Float, beatsPerBar: Int, accentMask: Int, volume: Float,
    ): Int
    private external fun nativeStart(handle: Long)
    private external fun nativeStop(handle: Long)
    private external fun nativeRender(handle: Long, out: ShortArray, frames: Int): Int
    private external fun nativeBeatState(handle: Long, out: FloatArray)

    companion object {
        const val MIN_BPM = 30f
        const val MAX_BPM = 300f

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
