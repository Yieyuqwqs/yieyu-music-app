package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 耳机校正 EQ 的 Kotlin 门面。
 *
 * 内核是 C++17 参数 EQ 级联（dsp/headphone_eq.h），曲线表在
 * dsp/headphone_profiles.h：AutoEq 公开仓库的参数 EQ 数据
 * （MIT License，署名见仓库根 NOTICE-autoeq.txt），每款 10 个
 * biquad + 前置增益，校正到 AutoEq 的 Harman 目标。
 * 这里只负责句柄生命周期与参数转发，不做任何 DSP。
 *
 * [PROFILES] 是型号目录（id/名字/测量者），顺序与 native 曲线表
 * 一一对应、只许往后追加（持久化存 id）。曲线数值只在 native 一份，
 * Kotlin 不抄第二份；目录是否与 native 一致由
 * [NativeAudioBridge.headphoneProfileCount] 校验，不一致时 UI
 * 如实显示不可用，不拿错型号的曲线糊过去。
 *
 * 强度 0..1 线性缩放全部增益（含前置增益）；关闭/强度 0 且过渡
 * 完成时逐字节直通；换型号 30ms 交叉淡变；零延迟。
 * 音频线程只调 [process]，内部零分配。句柄由 [NativeHandleGuard]
 * 守卫：close 与 process/setter 真互斥，忘 close 时有兜底回收。
 *
 * 缓冲区契约同 [NativeVocal]：direct + 小端；从各自 position 起
 * 处理 [sampleCount] 个交错样本（position 必须样本对齐），
 * sampleCount 必须是 channels 的整数倍且不超过两边 remaining，
 * 否则返回 0 不进 JNI。input 与 output 可以是同一 buffer。
 */
class NativeHeadphoneEq(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

    init {
        if (NativeAudioBridge.isUsable &&
            NativeValidate.validRateChannels(sampleRate, channels)
        ) {
            try {
                guard.install(nativeCreate(sampleRate, channels))
            } catch (e: LinkageError) {
                guard.markFatal(e)
            }
        }
        guard.registerForCleanup(this)
    }

    fun setEnabled(enabled: Boolean): Boolean =
        guard.withHandle { nativeSetEnabled(it, enabled) } != null

    /** 设置型号 id（[PROFILES] 下标）；非法值或 so 不可用返回 false 且不改旧值 */
    fun setProfile(profile: Int): Boolean {
        if (profile !in PROFILES.indices) return false
        return guard.withHandle { nativeSetProfile(it, profile) == 1 } == true
    }

    /** 强度 0..1（有限值自动夹取）；NaN/±Inf 或 so 不可用返回 false 且不改旧值 */
    fun setStrength(strength: Float): Boolean {
        if (!strength.isFinite()) return false
        val sanitized = strength.coerceIn(0f, 1f)
        return guard.withHandle { nativeSetStrength(it, sanitized) == 1 } == true
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /**
     * 音频线程调用。返回处理帧数；关闭/强度 0 且过渡完成时逐字节直通。
     * 参数非法或 so 不可用返回 0，调用方必须回退。
     */
    fun process(input: ByteBuffer, output: ByteBuffer, sampleCount: Int): Int {
        if (sampleCount <= 0 || channels <= 0 || sampleCount % channels != 0) return 0
        if (!NativeValidate.isUsableBuffer(input, writable = false) ||
            !NativeValidate.isUsableBuffer(output, writable = true)
        ) {
            return 0
        }
        if (input.position() % 2 != 0 || output.position() % 2 != 0) return 0
        val lengthBytes = sampleCount.toLong() * 2L
        if (lengthBytes > input.remaining() || lengthBytes > output.remaining()) return 0
        return guard.withHandle { handle ->
            nativeProcess(
                handle,
                input,
                input.position() / 2,
                output,
                output.position() / 2,
                sampleCount,
            )
        } ?: 0
    }

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeSetEnabled(handle: Long, enabled: Boolean)
    private external fun nativeSetProfile(handle: Long, profile: Int): Int
    private external fun nativeSetStrength(handle: Long, strength: Float): Int
    private external fun nativeReset(handle: Long)
    private external fun nativeProcess(
        handle: Long,
        input: ByteBuffer,
        inputOffsetSamples: Int,
        output: ByteBuffer,
        outputOffsetSamples: Int,
        sampleCount: Int,
    ): Int

    /** 型号目录条目：[id] 即 native 曲线表下标，[source] 为 AutoEq 测量者 */
    data class Profile(val id: Int, val name: String, val source: String)

    companion object {
        /**
         * 内置型号目录。顺序 = dsp/headphone_profiles.h 的 kProfiles，
         * 只许往后追加。没有数据的型号不列——宁缺毋滥，不编曲线。
         */
        val PROFILES: List<Profile> = listOf(
            Profile(0, "Apple AirPods Pro", "crinacle (711)"),
            Profile(1, "Apple AirPods Pro 2 (ANC mode)", "crinacle (711)"),
            Profile(2, "Apple EarPods", "Super Review"),
            Profile(3, "Sony WF-1000XM4", "oratory1990"),
            Profile(4, "Samsung Galaxy Buds2 Pro", "oratory1990"),
            Profile(5, "Moondrop Aria", "oratory1990"),
            Profile(6, "Moondrop Chu", "oratory1990"),
            Profile(7, "Truthear x Crinacle Zero", "oratory1990"),
            Profile(8, "KZ ZSN Pro", "crinacle (711)"),
            Profile(9, "Sony WH-1000XM4", "oratory1990"),
            Profile(10, "Sony WH-1000XM5", "oratory1990"),
            Profile(11, "Bose QuietComfort 45", "oratory1990"),
            Profile(12, "Sennheiser HD 600", "oratory1990"),
            Profile(13, "Sennheiser HD 650", "oratory1990"),
            Profile(14, "Sennheiser HD 560S", "oratory1990"),
            Profile(15, "Beyerdynamic DT 770 Pro", "oratory1990"),
            Profile(16, "Beyerdynamic DT 990 Pro", "oratory1990"),
            Profile(17, "Audio-Technica ATH-M50x", "oratory1990"),
            Profile(18, "AKG K371", "oratory1990"),
            Profile(19, "Sony MDR-7506", "oratory1990"),
            Profile(20, "HIFIMAN Sundara (post-2020 earpads)", "oratory1990"),
        )

        /** 目录与 native 曲线表是否一致（so 不可用/缺符号时为 false） */
        val catalogMatchesNative: Boolean
            get() = NativeAudioBridge.headphoneProfileCount == PROFILES.size

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
