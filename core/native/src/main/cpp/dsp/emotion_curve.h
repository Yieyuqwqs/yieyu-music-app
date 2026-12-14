// 歌词情绪曲线融合内核纯 C++17，无状态：把每段的 valence 效价 -1..1歌词关键词词典打分，
// Kotlin 侧 arousal 唤醒 0..1关键词强度 + 歌词密度。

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

/** @param valence/arousal/energy 等长数组，count>=2 才有曲线意义；
 * energy<0 表示该段能量未知。bpm<=0 表示未知。 */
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
        // 只在已知段之间插值；首尾之外的未知段保持未知（只用 arousal）——把最后测到的能量平推到没播到的高潮段，会把真高潮压没，
        // 那是编数据不是分析。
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
