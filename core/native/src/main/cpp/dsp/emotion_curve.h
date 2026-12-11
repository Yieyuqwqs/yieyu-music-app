// ---------------------------------------------------------------------------
// 歌词情绪曲线融合内核（纯 C++17，无状态）：把每段的
//   valence 效价 -1..1（歌词关键词词典打分，Kotlin 侧）
//   arousal 唤醒 0..1（关键词强度 + 歌词密度，Kotlin 侧）
//   energy  音频能量 0..1（波形峰值桶均值；-1 = 还没播到，未知）
// 融合成整首的情绪走势：
//   intensity 情绪强度 = 0.55·arousal + 0.45·energy（能量未知段
//     先用已知段线性插值补齐，整首未知则只用 arousal——如实降级，
//     不编能量）；BPM 只做整体唤醒基线微调（快歌整体抬一点），
//     不改变曲线形状，避免「BPM 高=高潮」的假推断；
//   mood 情绪色彩 = valence（正=明亮，负=低沉）；
//   两条曲线各做两次 [1,2,1]/4 平滑（段间不跳变）；
//   高潮段 = intensity ≥ max(0.68, 均值+0.16) 的连续段，
//     相邻高潮段合并，每段报峰值段下标供 UI 标注/点按跳播。
// 全部是确定性数值运算，主机可复算验证；词典在 Kotlin 侧可单测，
// 融合口径在这里一处定义，UI 不各算各的。
// ---------------------------------------------------------------------------

#ifndef YIEYU_EMOTION_CURVE_H
#define YIEYU_EMOTION_CURVE_H

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <vector>

namespace yieyu {
namespace emotion {

struct ClimaxSegment {
    int start = 0;  // 段下标（含）
    int end = 0;    // 段下标（含）
    int peak = 0;   // 峰值段下标
    float peak_intensity = 0.0f;
};

struct CurveResult {
    std::vector<float> intensity;  // 0..1
    std::vector<float> mood;       // -1..1
    std::vector<ClimaxSegment> climaxes;
    /** 能量覆盖率 0..1：多少段有真实音频能量（UI 如实标注） */
    float energy_coverage = 0.0f;
    float mean_intensity = 0.0f;
};

inline float clampFinite(float v, float lo, float hi, float fallback) {
    if (!std::isfinite(v)) return fallback;
    return std::max(lo, std::min(hi, v));
}

inline void smooth121(std::vector<float> &values) {
    if (values.size() < 3) return;
    std::vector<float> next = values;
    for (size_t i = 0; i < values.size(); ++i) {
        const float left = values[i == 0 ? 0 : i - 1];
        const float right =
            values[i + 1 >= values.size() ? values.size() - 1 : i + 1];
        next[i] = (left + 2.0f * values[i] + right) * 0.25f;
    }
    values.swap(next);
}

/**
 * @param valence/arousal/energy 等长数组，count>=2 才有曲线意义；
 *        energy<0 表示该段能量未知。bpm<=0 表示未知。
 */
inline CurveResult computeCurve(const float *valence, const float *arousal,
                                const float *energy, int count, float bpm) {
    CurveResult result;
    if (valence == nullptr || arousal == nullptr || energy == nullptr ||
        count < 2) {
        return result;
    }
    // 能量补齐：已知段之间线性插值，首尾外推最近已知；整首未知全 -1
    std::vector<float> filled((size_t) count, -1.0f);
    int known = 0;
    for (int i = 0; i < count; ++i) {
        if (std::isfinite(energy[i]) && energy[i] >= 0.0f) {
            filled[(size_t) i] = std::min(1.0f, energy[i]);
            ++known;
        }
    }
    result.energy_coverage = (float) known / (float) count;
    if (known > 0) {
        // 只在已知段之间插值；首尾之外的未知段保持未知（只用
        // arousal）——把最后测到的能量平推到没播到的高潮段，
        // 会把真高潮压没，那是编数据不是分析。
        int first = 0;
        while (filled[(size_t) first] < 0.0f) ++first;
        int prev = first;
        for (int i = first + 1; i < count; ++i) {
            if (filled[(size_t) i] >= 0.0f) {
                for (int j = prev + 1; j < i; ++j) {
                    const float t = (float) (j - prev) / (float) (i - prev);
                    filled[(size_t) j] =
                        filled[(size_t) prev] +
                        (filled[(size_t) i] - filled[(size_t) prev]) * t;
                }
                prev = i;
            }
        }
    }
    // BPM 基线：60..180 映射到 -0.04..+0.04 的整体微调，未知为 0
    float bpm_lift = 0.0f;
    if (std::isfinite(bpm) && bpm > 0.0f) {
        const float t = clampFinite((bpm - 60.0f) / 120.0f, 0.0f, 1.0f, 0.5f);
        bpm_lift = (t - 0.5f) * 0.08f;
    }
    result.intensity.assign((size_t) count, 0.0f);
    result.mood.assign((size_t) count, 0.0f);
    for (int i = 0; i < count; ++i) {
        const float a = clampFinite(arousal[i], 0.0f, 1.0f, 0.35f);
        const float e = filled[(size_t) i];
        float intensity = e >= 0.0f ? 0.55f * a + 0.45f * e : a;
        intensity = clampFinite(intensity + bpm_lift, 0.0f, 1.0f, a);
        result.intensity[(size_t) i] = intensity;
        result.mood[(size_t) i] = clampFinite(valence[i], -1.0f, 1.0f, 0.0f);
    }
    smooth121(result.intensity);
    smooth121(result.intensity);
    smooth121(result.mood);
    smooth121(result.mood);

    double sum = 0.0;
    for (float v : result.intensity) sum += v;
    result.mean_intensity = (float) (sum / count);
    const float threshold =
        std::max(0.68f, result.mean_intensity + 0.16f);
    int i = 0;
    while (i < count) {
        if (result.intensity[(size_t) i] < threshold) {
            ++i;
            continue;
        }
        ClimaxSegment segment;
        segment.start = i;
        segment.peak = i;
        segment.peak_intensity = result.intensity[(size_t) i];
        while (i < count && result.intensity[(size_t) i] >= threshold) {
            if (result.intensity[(size_t) i] > segment.peak_intensity) {
                segment.peak_intensity = result.intensity[(size_t) i];
                segment.peak = i;
            }
            segment.end = i;
            ++i;
        }
        result.climaxes.push_back(segment);
    }
    return result;
}

}  // namespace emotion
}  // namespace yieyu

#endif  // YIEYU_EMOTION_CURVE_H
