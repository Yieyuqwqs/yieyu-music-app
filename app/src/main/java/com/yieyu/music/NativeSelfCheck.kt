package com.yieyu.music

import android.util.Log
import com.yieyu.core.nativebridge.NativeAudioBridge
import kotlin.math.PI
import kotlin.math.sin

/**
 * 启动自检（P0-2）：确认 .so 真的加载成功、FFT 真的出数。
 * 只打日志，不影响启动；冒烟时 `adb logcat -s yieyu-native:V` 看。
 */
internal object NativeSelfCheck {

    private const val TAG = "yieyu-native"
    private const val FREQ_HZ = 1_000.0
    private const val SAMPLE_RATE = 44_100

    /** 自检结果：既写日志，也给设置页显示（证明 C/C++ 真的接上了） */
    data class Status(
        val libraryOk: Boolean,
        val version: String,
        val fftWritten: Int,
        val peakBin: Int,
        val peakLevel: Float,
        val gainClamped: Short,
        val error: String? = null,
    ) {
        val summary: String
            get() = when {
                !libraryOk -> "so 未加载：${error ?: "未知"}"
                fftWritten <= 0 -> "FFT 无输出"
                else -> "ok · ${version.substringBefore(" (")} · fft=$fftWritten bin · 峰值bin=$peakBin"
            }
    }

    @Volatile
    var lastStatus: Status? = null
        private set

    fun run() {
        if (!NativeAudioBridge.isAvailable) {
            val error = NativeAudioBridge.loadError() ?: "未知"
            Log.e(TAG, "JNI 加载失败：$error")
            lastStatus = Status(false, NativeAudioBridge.UNAVAILABLE, 0, 0, 0f, 0, error)
            return
        }

        Log.i(TAG, "引擎版本：${NativeAudioBridge.version}")

        // 1kHz 正弦（44.1kHz 单声道）：峰值 bin 应接近 1kHz 位置
        val pcm = ShortArray(NativeAudioBridge.FFT_SIZE) { i ->
            (sin(2.0 * PI * FREQ_HZ * i / SAMPLE_RATE) * 16_000.0).toInt().toShort()
        }
        val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
        val written = NativeAudioBridge.spectrum(pcm, pcm.size, 1, bins)

        if (written <= 0) {
            Log.e(TAG, "FFT 无输出：检查 so 是否被裁掉、JNI 符号是否匹配")
            lastStatus = Status(true, NativeAudioBridge.version, 0, 0, 0f, 0)
            return
        }

        var peak = 0
        for (i in 1 until written) {
            if (bins[i] > bins[peak]) peak = i
        }
        val level = NativeAudioBridge.peakLevel(pcm, pcm.size, 1)

        // 增益 + 限幅：30000 * 2.0 必须夹到 32767（硬限幅）
        val loud = ShortArray(4) { 30_000 }
        NativeAudioBridge.applyGain(loud, loud.size, 2f)

        // 软限幅：抬音量但不削成方波，结果应小于硬限幅但足够响
        val soft = ShortArray(4) { 30_000 }
        NativeAudioBridge.applyGainSoft(soft, soft.size, 2f)

        Log.i(TAG, "FFT written=$written peakBin=$peak level=${bins[peak]} peak=$level")
        Log.i(TAG, "硬限幅=${loud[0]}（期望 32767） 软限幅=${soft[0]}（应 < 32767 且 > 30000）")

        lastStatus = Status(
            libraryOk = true,
            version = NativeAudioBridge.version,
            fftWritten = written,
            peakBin = peak,
            peakLevel = level,
            gainClamped = loud[0],
        )
    }
}
