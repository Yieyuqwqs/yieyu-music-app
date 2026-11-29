package com.yieyu.feature.player

/**
 * 31 段均衡的预设。
 *
 * 频段与 C 侧 eq31 的中心频率一致（20Hz~20kHz，三分之一倍频程）。
 * 增益单位是 dB，长度固定 31，直接喂给 yieyu_eq31_set_gains31。
 *
 * 为什么先做预设而不是 31 根推子：先把"能不能听出差别"验证掉，
 * 再决定要不要做完整的 31 段编辑界面（那是 P4 的活儿）。
 */
internal val EQ_BAND_HZ = intArrayOf(
    20, 25, 31, 40, 50, 63, 80, 100, 125, 160,
    200, 250, 315, 400, 500, 630, 800, 1000, 1250, 1600,
    2000, 2500, 3150, 4000, 5000, 6300, 8000, 10000, 12500, 16000, 20000,
)

enum class EqPreset(val label: String) {
    OFF("关"),
    FLAT("平坦"),
    BASS("低音"),
    VOCAL("人声"),
    TREBLE("高音"),
    ;

    /** OFF 时 C 侧完全旁路（只做 memcpy） */
    val enabled: Boolean get() = this != OFF

    fun gains(): FloatArray {
        val gains = FloatArray(EQ_BAND_HZ.size)
        EQ_BAND_HZ.forEachIndexed { index, hz ->
            gains[index] = when (this) {
                OFF, FLAT -> 0f
                BASS -> when {
                    hz <= 80 -> 6f
                    hz <= 200 -> 6f - (hz - 80) * 0.025f   // 200Hz ≈ 3dB
                    hz <= 500 -> 3f - (hz - 200) * 0.01f   // 500Hz ≈ 0dB
                    else -> 0f
                }
                VOCAL -> when {
                    hz < 200 -> -2f
                    hz < 1000 -> 1f
                    hz <= 4000 -> 4f
                    else -> 2f
                }
                TREBLE -> when {
                    hz < 2000 -> 0f
                    hz < 6000 -> 2f
                    else -> 5f
                }
            }
        }
        return gains
    }
}
