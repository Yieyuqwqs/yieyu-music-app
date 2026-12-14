// 31 段均衡的 10 组曲线（平坦 + 老项目 Yieyu-music 的 9 组预设，纯数据 + 只读访问）；
// 为什么换回老项目的数值（2026-12-13 夜雨真机反馈"没什么对比度"）。

#ifndef YIEYU_EQ31_PRESETS_H
#define YIEYU_EQ31_PRESETS_H

namespace yieyu {

/** 曲线组数（平坦 + 老项目 9 组） */
constexpr int EQ31_PRESET_COUNT = 10;

/** 每组的段数，与 eq31 的 31 段一一对应 */
constexpr int EQ31_PRESET_BANDS = 31;

/** 频率顺序（Hz），仅供注释与测试对照；真正的中心频率在 eq31.h 里。 */
inline const float *eq31_preset_gains(int preset) {
    /* 0 · 平坦：全 0（基准，等价于关） */
    static const float kFlat[EQ31_PRESET_BANDS] = {
            0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.0f,
    };
    /* 1 · 流行：老项目十段 [6, 5, -3, -2, 5, 4, -4, -3, 6, 4] 经 log 插值到 31 段，峰峰 10dB */
    static const float kPop[EQ31_PRESET_BANDS] = {
            6.0f, 6.0f, 6.0f, 5.5f, 5.5f, 5.0f, 2.0f, -0.5f, -3.0f, -2.5f,
            -2.5f, -2.0f, 0.5f, 2.5f, 5.0f, 4.5f, 4.5f, 4.0f, 1.5f, -1.5f,
            -4.0f, -3.5f, -3.5f, -3.0f, 0.0f, 3.0f, 6.0f, 5.5f, 4.5f, 4.0f,
            4.0f,
    };
    /* 2 · 舞曲：老项目十段 [4, 3, -4, -6, 0, 0, 3, 4, 4, 5] 经 log 插值到 31 段，峰峰 11dB */
    static const float kDance[EQ31_PRESET_BANDS] = {
            4.0f, 4.0f, 4.0f, 3.5f, 3.5f, 3.0f, 0.5f, -2.0f, -4.0f, -4.5f,
            -5.5f, -6.0f, -4.0f, -2.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 2.0f,
            3.0f, 3.5f, 3.5f, 4.0f, 4.0f, 4.0f, 4.0f, 4.5f, 4.5f, 5.0f,
            5.0f,
    };
    /* 3 · 摇滚：老项目十段 [7, 6, 2, 1, -3, -4, 2, 1, 4, 5] 经 log 插值到 31 段，峰峰 11dB */
    static const float kRock[EQ31_PRESET_BANDS] = {
            7.0f, 7.0f, 7.0f, 6.5f, 6.5f, 6.0f, 4.5f, 3.5f, 2.0f, 1.5f,
            1.5f, 1.0f, -0.5f, -1.5f, -3.0f, -3.5f, -3.5f, -4.0f, -2.0f, 0.0f,
            2.0f, 1.5f, 1.5f, 1.0f, 2.0f, 3.0f, 4.0f, 4.5f, 4.5f, 5.0f,
            5.0f,
    };
    /* 4 · 古典：老项目十段 [6, 7, 1, 2, -1, 1, -4, -6, -7, -8] 经 log 插值到 31 段，峰峰 15dB */
    static const float kClassical[EQ31_PRESET_BANDS] = {
            6.0f, 6.0f, 6.0f, 6.5f, 6.5f, 7.0f, 5.0f, 3.0f, 1.0f, 1.5f,
            1.5f, 2.0f, 1.0f, 0.0f, -1.0f, -0.5f, 0.5f, 1.0f, -0.5f, -2.5f,
            -4.0f, -4.5f, -5.5f, -6.0f, -6.5f, -6.5f, -7.0f, -7.5f, -7.5f, -8.0f,
            -8.0f,
    };
    /* 5 · 人声：老项目十段 [-5, -6, -4, -3, 3, 4, 5, 4, -3, -3] 经 log 插值到 31 段，峰峰 11dB */
    static const float kVocal[EQ31_PRESET_BANDS] = {
            -5.0f, -5.0f, -5.0f, -5.5f, -5.5f, -6.0f, -5.5f, -4.5f, -4.0f, -3.5f,
            -3.5f, -3.0f, -1.0f, 1.0f, 3.0f, 3.5f, 3.5f, 4.0f, 4.5f, 4.5f,
            5.0f, 4.5f, 4.5f, 4.0f, 1.5f, -0.5f, -3.0f, -3.0f, -3.0f, -3.0f,
            -3.0f,
    };
    /* 6 · 慢歌：老项目十段 [5, 4, 2, 0, -2, 0, 3, 6, 7, 8] 经 log 插值到 31 段，峰峰 10dB */
    static const float kSlow[EQ31_PRESET_BANDS] = {
            5.0f, 5.0f, 5.0f, 4.5f, 4.5f, 4.0f, 3.5f, 2.5f, 2.0f, 1.5f,
            0.5f, 0.0f, -0.5f, -1.5f, -2.0f, -1.5f, -0.5f, 0.0f, 1.0f, 2.0f,
            3.0f, 4.0f, 5.0f, 6.0f, 6.5f, 6.5f, 7.0f, 7.5f, 7.5f, 8.0f,
            8.0f,
    };
    /* 7 · 电子乐：老项目十段 [6, 5, 0, -5, -4, 0, 6, 8, 8, 7] 经 log 插值到 31 段，峰峰 13dB */
    static const float kElectronic[EQ31_PRESET_BANDS] = {
            6.0f, 6.0f, 6.0f, 5.5f, 5.5f, 5.0f, 3.0f, 1.5f, 0.0f, -2.0f,
            -3.5f, -5.0f, -4.5f, -4.5f, -4.0f, -2.5f, -1.5f, 0.0f, 2.0f, 4.0f,
            6.0f, 6.5f, 7.5f, 8.0f, 8.0f, 8.0f, 8.0f, 7.5f, 7.5f, 7.0f,
            7.0f,
    };
    /* 8 · 重低音：老项目十段 [8, 7, 5, 4, 0, 0, 0, 0, 0, 0] 经 log 插值到 31 段，峰峰 8dB */
    static const float kSubwoofer[EQ31_PRESET_BANDS] = {
            8.0f, 8.0f, 8.0f, 7.5f, 7.5f, 7.0f, 6.5f, 5.5f, 5.0f, 4.5f,
            4.5f, 4.0f, 2.5f, 1.5f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.0f,
    };
    /* 9 · 柔和：老项目十段 [-5, -5, -4, -4, 3, 2, 4, 4, 0, 0] 经 log 插值到 31 段，峰峰 9dB */
    static const float kSoft[EQ31_PRESET_BANDS] = {
            -5.0f, -5.0f, -5.0f, -5.0f, -5.0f, -5.0f, -4.5f, -4.5f, -4.0f, -4.0f,
            -4.0f, -4.0f, -1.5f, 0.5f, 3.0f, 2.5f, 2.5f, 2.0f, 2.5f, 3.5f,
            4.0f, 4.0f, 4.0f, 4.0f, 2.5f, 1.5f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.0f,
    };

    switch (preset) {
        case 0: return kFlat;
        case 1: return kPop;
        case 2: return kDance;
        case 3: return kRock;
        case 4: return kClassical;
        case 5: return kVocal;
        case 6: return kSlow;
        case 7: return kElectronic;
        case 8: return kSubwoofer;
        case 9: return kSoft;
        default: return nullptr;
    }
}

/** 组名（调试与自检报告用；界面上的中文名在 Kotlin 侧，两边靠 id 对齐） */
inline const char *eq31_preset_name(int preset) {
    static const char *kNames[EQ31_PRESET_COUNT] = {
            "flat", "pop", "dance", "rock", "classical", "vocal", "slow", "electronic", "subwoofer", "soft",
    };
    return (preset >= 0 && preset < EQ31_PRESET_COUNT) ? kNames[preset] : "?";
}

}  // namespace yieyu

#endif  // YIEYU_EQ31_PRESETS_H
