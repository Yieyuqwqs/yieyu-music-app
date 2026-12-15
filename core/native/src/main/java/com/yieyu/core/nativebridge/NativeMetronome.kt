package com.yieyu.core.nativebridge

import java.io.Closeable

/** 节拍器（样本级排程合成，内核 dsp/metronome.h）。渲染线程连续 [render] 喂 AudioTrack；
 * UI 线程读 [beatState] 闪拍点。 */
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
        guard.installIf(
            NativeAudioBridge.isUsable &&
            sampleRate in 8_000..192_000 &&
            channels in 1..2,
        ) { nativeCreate(sampleRate, channels) }
        guard.registerForCleanup(this)
    }

    fun setParams(bpm: Float, beatsPerBar: Int, accentMask: Int, volume: Float): Boolean {
        val safeBpm = bpm.finiteCoercedOrNull(MIN_BPM, MAX_BPM) ?: return false
        val safeVolume = volume.finiteCoercedOrNull(0f, 1f) ?: return false
        return guard.withHandle {
            nativeSetParams(it, safeBpm, beatsPerBar.coerceIn(1, 12), accentMask, safeVolume) == 1
        } == true
    }

    fun start(): Boolean = guard.withHandle { nativeStart(it) } != null
    fun stop(): Boolean = guard.withHandle { nativeStop(it) } != null

    /** 渲染 [frames] 帧到 [out]（长度须 >= frames*channels）；返回帧数 */
    fun render(out: ShortArray, frames: Int): Int =
        (frames > 0 && out.size >= frames * channels).whenValid(0) {
            guard.withHandle { nativeRender(it, out, frames) } ?: 0
        }

    fun beatState(): BeatState? {
        val out = FloatArray(3)
        val ok = guard.withHandle { nativeBeatState(it, out) } != null
        return ok.takeIf { it }?.let { BeatState(out[0].toInt(), out[1], out[2].toLong()) }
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
        init { NativeBindTable.ensure() }
        const val MIN_BPM = 30f
        const val MAX_BPM = 300f

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
