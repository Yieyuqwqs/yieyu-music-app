// ---------------------------------------------------------------------------
// 内置耳机校正曲线表（参数 EQ：每款 1 个前置增益 + 10 个 biquad）。
//
// 数据来源：AutoEq 公开仓库（Jaakko Pasanen，MIT License，见仓库根目录
// NOTICE-autoeq.txt）的 results/<测量者>/<类型>/<型号>/<型号> ParametricEQ.txt，
// 2026-12-11 取自 master 分支提交 7ae0f56d53074872b028649617a22bbb4232feb7，
// 数值逐项原样抄录（Preamp / Filter 类型 / Fc / Gain / Q），未做任何改动或插值。
// 每款的测量者写在 source 字段；目标曲线为 AutoEq 对该类型耳机的默认
// Harman 目标。测量条件（耳罩/耳塞套/降噪模式）与型号名里标注的一致，
// 实际佩戴差异会让校正不完全贴合，强度推子就是为此留的。
//
// 顺序即 profile id（持久化存 id）：只允许往后追加，不许插队/重排，
// 否则老用户的已选型号会静默变成另一款。
// ---------------------------------------------------------------------------

#ifndef YIEYU_HEADPHONE_PROFILES_H
#define YIEYU_HEADPHONE_PROFILES_H

namespace yieyu {
namespace headphone {

enum FilterType : int { kLowShelf = 0, kPeaking = 1, kHighShelf = 2 };

struct FilterSpec {
    FilterType type;
    float fc_hz;
    float gain_db;
    float q;
};

constexpr int kFiltersPerProfile = 10;

struct Profile {
    const char *name;
    const char *source;  // AutoEq 测量者（+ 测量夹具，如有）
    float preamp_db;
    FilterSpec filters[kFiltersPerProfile];
};

constexpr Profile kProfiles[] = {
    {"Apple AirPods Pro", "crinacle (711)", -6.0f, {
        {kLowShelf, 105.0f, 2.6f, 0.70f},
        {kPeaking, 514.0f, -4.4f, 0.68f},
        {kPeaking, 8903.0f, 6.0f, 1.66f},
        {kPeaking, 183.0f, 2.0f, 0.77f},
        {kPeaking, 4613.0f, 3.4f, 2.46f},
        {kHighShelf, 10000.0f, -0.5f, 0.70f},
        {kPeaking, 1517.0f, -1.0f, 2.33f},
        {kPeaking, 929.0f, 1.2f, 2.75f},
        {kPeaking, 44.0f, -0.5f, 2.16f},
        {kPeaking, 618.0f, -0.5f, 2.86f},
    }},
    {"Apple AirPods Pro 2 (ANC mode)", "crinacle (711)", -3.3f, {
        {kLowShelf, 105.0f, 0.5f, 0.70f},
        {kPeaking, 427.0f, -2.6f, 0.80f},
        {kPeaking, 3647.0f, 2.3f, 0.77f},
        {kPeaking, 9516.0f, 2.8f, 3.44f},
        {kPeaking, 76.0f, 1.9f, 1.34f},
        {kHighShelf, 10000.0f, -1.8f, 0.70f},
        {kPeaking, 5938.0f, 2.6f, 1.27f},
        {kPeaking, 6486.0f, -6.3f, 5.92f},
        {kPeaking, 1172.0f, 1.1f, 5.05f},
        {kPeaking, 3326.0f, -1.9f, 4.40f},
    }},
    {"Apple EarPods", "Super Review", -6.1f, {
        {kLowShelf, 105.0f, 6.1f, 0.70f},
        {kPeaking, 1953.0f, -14.2f, 0.83f},
        {kPeaking, 517.0f, 2.8f, 0.47f},
        {kPeaking, 3834.0f, 12.4f, 0.54f},
        {kPeaking, 5473.0f, -11.3f, 1.93f},
        {kHighShelf, 10000.0f, 4.1f, 0.70f},
        {kPeaking, 7639.0f, -2.5f, 4.40f},
        {kPeaking, 104.0f, -0.7f, 2.24f},
        {kPeaking, 69.0f, 0.9f, 3.84f},
        {kPeaking, 6382.0f, 0.9f, 6.00f},
    }},
    {"Sony WF-1000XM4", "oratory1990", -7.5f, {
        {kLowShelf, 105.0f, -0.6f, 0.70f},
        {kPeaking, 176.0f, -4.2f, 0.60f},
        {kPeaking, 9973.0f, 3.7f, 1.01f},
        {kPeaking, 6316.0f, 4.4f, 0.91f},
        {kPeaking, 498.0f, -1.4f, 1.46f},
        {kHighShelf, 10000.0f, 3.7f, 0.70f},
        {kPeaking, 1732.0f, 1.2f, 2.28f},
        {kPeaking, 3942.0f, -0.8f, 3.10f},
        {kPeaking, 978.0f, -0.3f, 1.49f},
        {kPeaking, 38.0f, -0.2f, 2.02f},
    }},
    {"Samsung Galaxy Buds2 Pro", "oratory1990", -2.3f, {
        {kLowShelf, 105.0f, -2.3f, 0.70f},
        {kPeaking, 7526.0f, 2.2f, 2.78f},
        {kPeaking, 266.0f, -0.8f, 1.35f},
        {kPeaking, 3426.0f, -2.3f, 3.70f},
        {kPeaking, 64.0f, 2.2f, 1.18f},
        {kHighShelf, 10000.0f, -3.8f, 0.70f},
        {kPeaking, 8817.0f, 1.6f, 2.28f},
        {kPeaking, 2283.0f, 1.2f, 3.75f},
        {kPeaking, 4955.0f, -1.2f, 5.11f},
        {kPeaking, 977.0f, 1.0f, 5.18f},
    }},
    {"Moondrop Aria", "oratory1990", -3.4f, {
        {kLowShelf, 105.0f, -0.2f, 0.70f},
        {kPeaking, 164.0f, -2.6f, 0.92f},
        {kPeaking, 6460.0f, 3.5f, 2.43f},
        {kPeaking, 659.0f, 1.4f, 1.59f},
        {kPeaking, 3108.0f, 0.5f, 1.51f},
        {kHighShelf, 10000.0f, -5.3f, 0.70f},
        {kPeaking, 8665.0f, 2.1f, 2.79f},
        {kPeaking, 1408.0f, -0.5f, 2.30f},
        {kPeaking, 54.0f, 0.9f, 5.32f},
        {kPeaking, 31.0f, -0.4f, 2.21f},
    }},
    {"Moondrop Chu", "oratory1990", -2.2f, {
        {kLowShelf, 105.0f, 0.8f, 0.70f},
        {kPeaking, 8728.0f, 2.3f, 2.40f},
        {kPeaking, 660.0f, 1.2f, 1.92f},
        {kPeaking, 165.0f, -1.2f, 1.08f},
        {kPeaking, 69.0f, 1.7f, 1.26f},
        {kHighShelf, 10000.0f, -2.5f, 0.70f},
        {kPeaking, 1470.0f, -1.1f, 1.68f},
        {kPeaking, 942.0f, 0.7f, 2.78f},
        {kPeaking, 4153.0f, 0.6f, 3.72f},
        {kPeaking, 2772.0f, -0.5f, 3.46f},
    }},
    {"Truthear x Crinacle Zero", "oratory1990", -4.3f, {
        {kLowShelf, 105.0f, 6.7f, 0.70f},
        {kPeaking, 254.0f, 3.6f, 0.38f},
        {kPeaking, 71.0f, -7.3f, 0.42f},
        {kPeaking, 4967.0f, -2.5f, 3.55f},
        {kPeaking, 2574.0f, -1.4f, 1.07f},
        {kHighShelf, 10000.0f, -2.1f, 0.70f},
        {kPeaking, 352.0f, -0.6f, 2.27f},
        {kPeaking, 658.0f, 0.6f, 2.25f},
        {kPeaking, 207.0f, 0.6f, 3.05f},
        {kPeaking, 1186.0f, -0.4f, 2.72f},
    }},
    {"KZ ZSN Pro", "crinacle (711)", -3.4f, {
        {kLowShelf, 105.0f, 1.0f, 0.70f},
        {kPeaking, 159.0f, -3.5f, 0.65f},
        {kPeaking, 800.0f, 4.0f, 0.86f},
        {kPeaking, 2280.0f, -3.5f, 1.30f},
        {kPeaking, 3292.0f, 4.6f, 4.16f},
        {kHighShelf, 10000.0f, -4.0f, 0.70f},
        {kPeaking, 4774.0f, -5.1f, 4.96f},
        {kPeaking, 6507.0f, 3.7f, 5.13f},
        {kPeaking, 8713.0f, 2.8f, 3.19f},
        {kPeaking, 3916.0f, 2.3f, 5.89f},
    }},
    {"Sony WH-1000XM4", "oratory1990", -6.1f, {
        {kLowShelf, 105.0f, -4.2f, 0.70f},
        {kPeaking, 143.0f, -5.2f, 1.10f},
        {kPeaking, 2289.0f, 6.1f, 1.57f},
        {kPeaking, 56.0f, 1.2f, 1.19f},
        {kPeaking, 5144.0f, -3.2f, 6.00f},
        {kHighShelf, 10000.0f, -1.0f, 0.70f},
        {kPeaking, 407.0f, 1.7f, 3.14f},
        {kPeaking, 6715.0f, 3.0f, 5.99f},
        {kPeaking, 1007.0f, 1.0f, 3.41f},
        {kPeaking, 576.0f, -1.2f, 3.55f},
    }},
    {"Sony WH-1000XM5", "oratory1990", -6.2f, {
        {kLowShelf, 105.0f, -3.2f, 0.70f},
        {kPeaking, 2448.0f, 6.9f, 2.46f},
        {kPeaking, 173.0f, -5.6f, 0.96f},
        {kPeaking, 3028.0f, -5.4f, 2.03f},
        {kPeaking, 1327.0f, 3.3f, 0.58f},
        {kHighShelf, 10000.0f, 4.9f, 0.70f},
        {kPeaking, 6110.0f, -2.3f, 5.81f},
        {kPeaking, 875.0f, -1.2f, 4.07f},
        {kPeaking, 1197.0f, 1.0f, 3.28f},
        {kPeaking, 63.0f, 0.4f, 2.13f},
    }},
    {"Bose QuietComfort 45", "oratory1990", -2.2f, {
        {kLowShelf, 105.0f, -1.4f, 0.70f},
        {kPeaking, 161.0f, -2.2f, 1.15f},
        {kPeaking, 5490.0f, -7.7f, 2.06f},
        {kPeaking, 4242.0f, 3.5f, 0.24f},
        {kPeaking, 2328.0f, -5.2f, 2.15f},
        {kHighShelf, 10000.0f, -7.0f, 0.70f},
        {kPeaking, 8352.0f, 2.9f, 1.93f},
        {kPeaking, 390.0f, 0.5f, 2.32f},
        {kPeaking, 6508.0f, -1.0f, 5.04f},
        {kPeaking, 70.0f, -0.1f, 1.97f},
    }},
    {"Sennheiser HD 600", "oratory1990", -6.3f, {
        {kLowShelf, 105.0f, 6.5f, 0.70f},
        {kPeaking, 125.0f, -2.7f, 0.55f},
        {kPeaking, 8445.0f, 3.3f, 1.61f},
        {kPeaking, 522.0f, 0.7f, 1.02f},
        {kPeaking, 1298.0f, -1.2f, 2.14f},
        {kHighShelf, 10000.0f, -3.1f, 0.70f},
        {kPeaking, 3158.0f, -1.8f, 3.67f},
        {kPeaking, 2166.0f, 0.9f, 3.32f},
        {kPeaking, 6639.0f, 2.2f, 5.82f},
        {kPeaking, 5433.0f, -1.2f, 5.70f},
    }},
    {"Sennheiser HD 650", "oratory1990", -6.1f, {
        {kLowShelf, 105.0f, 6.4f, 0.70f},
        {kPeaking, 8800.0f, 5.1f, 1.42f},
        {kPeaking, 118.0f, -3.1f, 0.50f},
        {kPeaking, 37.0f, 0.7f, 3.96f},
        {kPeaking, 3169.0f, -1.7f, 3.89f},
        {kHighShelf, 10000.0f, -2.1f, 0.70f},
        {kPeaking, 1227.0f, -1.2f, 2.53f},
        {kPeaking, 2055.0f, 1.2f, 3.23f},
        {kPeaking, 587.0f, 0.4f, 1.19f},
        {kPeaking, 5332.0f, -1.1f, 5.75f},
    }},
    {"Sennheiser HD 560S", "oratory1990", -6.6f, {
        {kLowShelf, 105.0f, 9.0f, 0.70f},
        {kPeaking, 8983.0f, 4.4f, 2.63f},
        {kPeaking, 54.0f, -5.4f, 0.48f},
        {kPeaking, 1148.0f, -1.5f, 2.38f},
        {kPeaking, 491.0f, 0.6f, 1.23f},
        {kHighShelf, 10000.0f, -3.9f, 0.70f},
        {kPeaking, 7451.0f, 2.0f, 3.91f},
        {kPeaking, 4502.0f, -1.7f, 6.00f},
        {kPeaking, 1937.0f, 0.9f, 3.93f},
        {kPeaking, 5639.0f, -0.9f, 6.00f},
    }},
    {"Beyerdynamic DT 770 Pro", "oratory1990", -5.1f, {
        {kLowShelf, 105.0f, -3.0f, 0.70f},
        {kPeaking, 6430.0f, -4.2f, 0.97f},
        {kPeaking, 3684.0f, 6.8f, 2.88f},
        {kPeaking, 213.0f, 3.5f, 2.46f},
        {kPeaking, 139.0f, -3.9f, 4.92f},
        {kHighShelf, 10000.0f, -5.4f, 0.70f},
        {kPeaking, 93.0f, 3.5f, 3.00f},
        {kPeaking, 9561.0f, 2.3f, 1.86f},
        {kPeaking, 45.0f, -1.3f, 1.74f},
        {kPeaking, 119.0f, -2.1f, 5.83f},
    }},
    {"Beyerdynamic DT 990 Pro", "oratory1990", -6.7f, {
        {kLowShelf, 105.0f, 10.1f, 0.70f},
        {kPeaking, 541.0f, 3.1f, 0.52f},
        {kPeaking, 64.0f, -7.4f, 0.38f},
        {kPeaking, 7731.0f, -4.6f, 1.06f},
        {kPeaking, 640.0f, 0.6f, 2.47f},
        {kHighShelf, 10000.0f, -9.8f, 0.70f},
        {kPeaking, 7136.0f, 3.1f, 2.08f},
        {kPeaking, 5897.0f, -4.8f, 5.30f},
        {kPeaking, 4193.0f, 1.1f, 1.51f},
        {kPeaking, 9436.0f, 2.7f, 3.53f},
    }},
    {"Audio-Technica ATH-M50x", "oratory1990", -3.1f, {
        {kLowShelf, 105.0f, 0.6f, 0.70f},
        {kPeaking, 156.0f, -5.2f, 0.73f},
        {kPeaking, 326.0f, 5.3f, 1.59f},
        {kPeaking, 7077.0f, 2.8f, 2.22f},
        {kPeaking, 3483.0f, 2.1f, 5.82f},
        {kHighShelf, 10000.0f, -4.1f, 0.70f},
        {kPeaking, 45.0f, -1.1f, 1.90f},
        {kPeaking, 66.0f, 1.4f, 3.59f},
        {kPeaking, 787.0f, -0.5f, 1.79f},
        {kPeaking, 1640.0f, 0.9f, 3.41f},
    }},
    {"AKG K371", "oratory1990", -5.6f, {
        {kLowShelf, 105.0f, -2.7f, 0.70f},
        {kPeaking, 182.0f, -2.3f, 1.23f},
        {kPeaking, 4038.0f, 5.0f, 3.60f},
        {kPeaking, 67.0f, 3.1f, 1.41f},
        {kPeaking, 1066.0f, -0.8f, 2.57f},
        {kHighShelf, 10000.0f, 2.4f, 0.70f},
        {kPeaking, 5564.0f, -1.6f, 3.89f},
        {kPeaking, 4232.0f, 0.9f, 5.03f},
        {kPeaking, 524.0f, 0.3f, 1.66f},
        {kPeaking, 2048.0f, 0.5f, 4.67f},
    }},
    {"Sony MDR-7506", "oratory1990", -5.8f, {
        {kLowShelf, 105.0f, 10.3f, 0.70f},
        {kPeaking, 5435.0f, -3.8f, 0.90f},
        {kPeaking, 847.0f, 1.9f, 0.70f},
        {kPeaking, 230.0f, 3.7f, 2.08f},
        {kPeaking, 48.0f, -9.5f, 0.52f},
        {kHighShelf, 10000.0f, 3.8f, 0.70f},
        {kPeaking, 7530.0f, -1.4f, 3.26f},
        {kPeaking, 2916.0f, -1.9f, 5.57f},
        {kPeaking, 3748.0f, 2.6f, 5.91f},
        {kPeaking, 4456.0f, -1.6f, 6.00f},
    }},
    {"HIFIMAN Sundara (post-2020 earpads)", "oratory1990", -6.6f, {
        {kLowShelf, 105.0f, 8.9f, 0.70f},
        {kPeaking, 56.0f, -4.5f, 0.40f},
        {kPeaking, 971.0f, -1.8f, 1.62f},
        {kPeaking, 2115.0f, 2.1f, 2.21f},
        {kPeaking, 8270.0f, 1.4f, 0.96f},
        {kHighShelf, 10000.0f, -3.1f, 0.70f},
        {kPeaking, 246.0f, -0.6f, 1.21f},
        {kPeaking, 128.0f, 0.7f, 1.44f},
        {kPeaking, 59.0f, -0.6f, 2.26f},
        {kPeaking, 35.0f, 0.2f, 1.56f},
    }},
};

constexpr int kProfileCount =
    static_cast<int>(sizeof(kProfiles) / sizeof(kProfiles[0]));

}  // namespace headphone
}  // namespace yieyu

#endif  // YIEYU_HEADPHONE_PROFILES_H
