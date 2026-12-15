package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 耳机校正 EQ 的 Kotlin 门面。 */
class NativeHeadphoneEq(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

    init {
        guard.installIf(
            NativeAudioBridge.isUsable &&
            NativeValidate.validRateChannels(sampleRate, channels),
        ) { nativeCreate(sampleRate, channels) }
        guard.registerForCleanup(this)
    }

    fun setEnabled(enabled: Boolean): Boolean =
        guard.withHandle { nativeSetEnabled(it, enabled) } != null

    /** 设置型号 id（[PROFILES] 下标）；非法值或 so 不可用返回 false 且不改旧值 */
    fun setProfile(profile: Int): Boolean =
        (profile in PROFILES.indices).whenValid(false) {
            guard.withHandle { nativeSetProfile(it, profile) == 1 } == true
        }

    /** 强度 0..1（有限值自动夹取）；NaN/±Inf 或 so 不可用返回 false 且不改旧值 */
    fun setStrength(strength: Float): Boolean {
        val sanitized = strength.finiteCoercedOrNull(0f, 1f) ?: return false
        return guard.withHandle { nativeSetStrength(it, sanitized) == 1 } == true
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 音频线程调用。返回处理帧数；关闭/强度 0 且过渡完成时逐字节直通。参数非法或 so 不可用返回 0，
     * 调用方必须回退。 */
    fun process(input: ByteBuffer, output: ByteBuffer, sampleCount: Int): Int {
        return NativeValidate.validPcm16Process(input, output, sampleCount, channels)
            .whenValid(0) {
                guard.withHandle { handle ->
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
        init { NativeBindTable.ensure() }
        /** 内置型号目录。顺序 = dsp/headphone_profiles.h 的 kProfiles，
         * 只许往后追加。没有数据的型号不列——宁缺毋滥，不编曲线。 */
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
