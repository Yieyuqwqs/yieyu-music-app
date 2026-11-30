// ---------------------------------------------------------------------------
// 31 段均衡的 9 组原生曲线（纯数据 + 只读访问，无状态、无 JNI）
//
// 为什么放在 C++ 而不是 Kotlin：
// 1. 曲线的"唯一真相"只有一份。之前 Kotlin 里用 `hz <= 200` 这类分段插值凑曲线，
//    和 C 侧的中心频率表是两套东西，改一处另一处不会跟着动 —— 这就是会打架的隐患。
// 2. 曲线是给 31 段窄带滤波器用的，必须逐段设计，不能从 10 段插值出来：
//    窄带的 Q 值高，隔一段插个中间值，听感上是"塌"的。
// 3. 将来做自定义预设、用户导入，也是喂同一张 31 值表，口径不变。
//
// 约束：
// - 每组**必须正好 31 个值**，顺序与 eq31.h 的中心频率一致；
// - 范围 ±12dB（超过这个范围 31 段窄带容易啸叫，与 UI 的推子范围一致）；
// - 平坦组必须全 0 —— 它是"旁路等价"的基准，任何非 0 都会让 A/B 对比失真。
// ---------------------------------------------------------------------------

#ifndef YIEYU_EQ31_PRESETS_H
#define YIEYU_EQ31_PRESETS_H

namespace yieyu {

/** 曲线组数（含平坦） */
constexpr int EQ31_PRESET_COUNT = 9;

/** 每组的段数，与 eq31 的 31 段一一对应 */
constexpr int EQ31_PRESET_BANDS = 31;

/**
 * 频率顺序（Hz），仅供注释与测试对照；真正的中心频率在 eq31.h 里。
 * 20 25 31 40 50 63 80 100 125 160 200 250 315 400 500 630
 * 800 1k 1.25k 1.6k 2k 2.5k 3.15k 4k 5k 6.3k 8k 10k 12.5k 16k 20k
 */
inline const float *eq31_preset_gains(int preset) {
    /* 0 · 平坦：全 0（基准，等价于关） */
    static const float kFlat[EQ31_PRESET_BANDS] = {
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0,
    };
    /* 1 · 低音：40Hz 以下顶住，200Hz 之后干净退场，不糊中频 */
    static const float kBass[EQ31_PRESET_BANDS] = {
            6.0f, 6.0f, 6.0f, 5.5f, 5.0f, 4.5f, 4.0f, 3.5f, 3.0f, 2.5f,
            2.0f, 1.5f, 1.0f, 0.5f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.0f,
    };
    /* 2 · 人声：砍掉 200Hz 以下的浑浊，1k~4k 抬起咬字，8k 以上收一点齿音 */
    static const float kVocal[EQ31_PRESET_BANDS] = {
            -3.0f, -3.0f, -2.5f, -2.0f, -2.0f, -1.5f, -1.0f, -0.5f, 0.0f, 0.5f,
            1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 2.0f, 2.0f, 2.5f, 3.0f,
            3.5f, 4.0f, 3.5f, 3.0f, 2.5f, 2.0f, 1.5f, 1.0f, 0.5f, 0.0f,
            0.0f,
    };
    /* 3 · 高音：2k 之前一律不动，6k 之后逐段抬，20k 收到 +5.5 不刺 */
    static const float kTreble[EQ31_PRESET_BANDS] = {
            0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
            0.5f, 1.0f, 1.5f, 2.0f, 2.5f, 3.0f, 3.5f, 4.0f, 4.5f, 5.0f,
            5.5f,
    };
    /* 4 · 摇滚：经典微笑曲线，中频挖 -2dB 留出人声位置 */
    static const float kRock[EQ31_PRESET_BANDS] = {
            5.0f, 5.0f, 4.5f, 4.5f, 4.0f, 3.5f, 3.0f, 2.0f, 1.0f, 0.0f,
            -1.0f, -1.5f, -2.0f, -2.0f, -1.5f, -1.0f, 0.0f, 0.5f, 1.0f, 1.5f,
            2.0f, 2.5f, 3.0f, 3.0f, 3.5f, 3.5f, 4.0f, 4.0f, 4.5f, 4.5f,
            4.0f,
    };
    /* 5 · 流行：整体轻抬，1k 附近一小坡，6k 以上给一点空气感 */
    static const float kPop[EQ31_PRESET_BANDS] = {
            -1.0f, -1.0f, -0.5f, 0.0f, 0.0f, 0.5f, 1.0f, 1.0f, 1.0f, 0.5f,
            0.0f, 0.0f, 0.5f, 1.0f, 1.5f, 1.5f, 1.5f, 1.0f, 0.5f, 0.5f,
            0.5f, 1.0f, 1.5f, 2.0f, 2.5f, 3.0f, 3.0f, 2.5f, 2.0f, 1.5f,
            1.0f,
    };
    /* 6 · 古典：低频只减不加（防轰），高频缓慢抬，靠宽而浅的形状 */
    static const float kClassical[EQ31_PRESET_BANDS] = {
            -2.0f, -2.0f, -2.0f, -2.0f, -1.5f, -1.0f, -0.5f, 0.0f, 0.0f, 0.0f,
            0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.5f, 0.5f, 0.5f, 1.0f,
            1.0f, 1.5f, 1.5f, 2.0f, 2.0f, 2.5f, 2.5f, 3.0f, 3.0f, 3.0f,
            2.5f,
    };
    /* 7 · 电子：低频 +7 给下潜，300~600Hz 挖掉让 kick 干净，10k 之后给闪光 */
    static const float kElectronic[EQ31_PRESET_BANDS] = {
            7.0f, 7.0f, 6.5f, 6.0f, 5.5f, 5.0f, 4.5f, 4.0f, 3.0f, 2.0f,
            1.0f, 0.0f, -1.0f, -2.0f, -2.0f, -1.5f, -1.0f, 0.0f, 0.5f, 1.0f,
            1.5f, 2.0f, 2.5f, 3.0f, 3.5f, 4.0f, 4.5f, 5.0f, 5.0f, 4.5f,
            4.0f,
    };
    /* 8 · 柔和：高频负斜坡（削毛刺），低频轻垫。听久了不累的那一组 */
    static const float kSoft[EQ31_PRESET_BANDS] = {
            2.0f, 2.0f, 2.0f, 1.5f, 1.5f, 1.0f, 1.0f, 0.5f, 0.0f, 0.0f,
            0.0f, 0.0f, -0.5f, -0.5f, -0.5f, 0.0f, 0.0f, -0.5f, -1.0f, -1.5f,
            -2.0f, -2.5f, -3.0f, -3.5f, -3.5f, -3.0f, -2.5f, -2.0f, -1.5f, -1.0f,
            -0.5f,
    };

    switch (preset) {
        case 0: return kFlat;
        case 1: return kBass;
        case 2: return kVocal;
        case 3: return kTreble;
        case 4: return kRock;
        case 5: return kPop;
        case 6: return kClassical;
        case 7: return kElectronic;
        case 8: return kSoft;
        default: return nullptr;
    }
}

/** 组名（调试与自检报告用；界面上的中文名在 Kotlin 侧，两边靠 id 对齐） */
inline const char *eq31_preset_name(int preset) {
    static const char *kNames[EQ31_PRESET_COUNT] = {
            "flat", "bass", "vocal", "treble", "rock", "pop", "classical", "electronic", "soft",
    };
    return (preset >= 0 && preset < EQ31_PRESET_COUNT) ? kNames[preset] : "?";
}

}  // namespace yieyu

#endif  // YIEYU_EQ31_PRESETS_H
