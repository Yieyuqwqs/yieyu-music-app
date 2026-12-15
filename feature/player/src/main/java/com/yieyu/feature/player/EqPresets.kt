package com.yieyu.feature.player

import com.yieyu.core.nativebridge.NativeAudioBridge

/** 31 段均衡的 10 组曲线（平坦 + 老项目 Yieyu-music 的 9 组预设）。 */
internal val EQ_BAND_HZ = intArrayOf(
    20, 25, 31, 40, 50, 63, 80, 100, 125, 160,
    200, 250, 315, 400, 500, 630, 800, 1000, 1250, 1600,
    2000, 2500, 3150, 4000, 5000, 6300, 8000, 10000, 12500, 16000, 20000,
)

/** @param nativeId 对应 `eq31_presets.h` 里的组序号；-1 = 关（C 层完全旁路）；
 *  */
enum class EqPreset(val label: String, val nativeId: Int) {
    OFF("关", -1),
    FLAT("平坦", 0),
    POP("流行", 1),
    DANCE("舞曲", 2),
    ROCK("摇滚", 3),
    CLASSICAL("古典", 4),
    VOCAL("人声", 5),
    SLOW("慢歌", 6),
    ELECTRONIC("电子乐", 7),
    // 枚举名保留 BASS：存量设置里存的是这个名字，改名会让已选重低音的用户掉回「关」
    BASS("重低音", 8),
    SOFT("柔和", 9),
    ;

    /** OFF 时 C 侧完全旁路（只做 memcpy） */
    val enabled: Boolean get() = this != OFF

    /** 31 段曲线（dB）。so 未加载 = null，调用方必须如实处理 */
    fun gainsOrNull(): FloatArray? =
        nativeId.takeIf { it < 0 }?.let { FloatArray(EQ_BAND_HZ.size) }
            ?: NativeAudioBridge.eqPresetGains(nativeId)

    /** 兼容旧调用点的取值：要不到表时返回全 0（配合 [enabled] 就是旁路）。新代码请优先用 [gainsOrNull]，
     * 以便把"不可用"如实告诉用户。 */
    fun gains(): FloatArray = gainsOrNull() ?: FloatArray(EQ_BAND_HZ.size)
}
