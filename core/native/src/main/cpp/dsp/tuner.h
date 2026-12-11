// ---------------------------------------------------------------------------
// 调音器音高检测内核（纯 C++17）：YIN 算法（de Cheveigné & Kawahara）。
//
// 为什么不用练歌那套自相关：调音器要测乐器弦（吉他低音 E2=82Hz、
// 贝斯 E1=41Hz），且对「偏多少音分」敏感。YIN 的差分函数 + 累积
// 均值归一化（CMNDF）对倍频误判（把 82Hz 测成 164Hz）的抑制明显
// 好于普通自相关，抛物线插值后周期精度够 ±1 音分量级。
// 范围 30..2000Hz（贝斯低音到小提琴 E 弦以上）；帧长建议 4096
// @44.1k（93ms，容纳 41Hz 的 3.8 个周期）。O(n·lag) 约 4096×1470
// ≈ 600 万次乘加，录音线程每 46ms 一帧远低于实时预算。
// 无明确音高（静音/噪声/CMNDF 峰太浅）如实报 hz=0，不编音高。
// ---------------------------------------------------------------------------

#ifndef YIEYU_TUNER_H
#define YIEYU_TUNER_H

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <vector>

namespace yieyu {
namespace tuner {

static constexpr float kMinHz = 30.0f;
static constexpr float kMaxHz = 2000.0f;
/** RMS 低于此（约 -50dBFS）视为没在发声 */
static constexpr float kMinRms = 0.003f;
/** CMNDF 低于此才认周期（YIN 论文推荐 0.1..0.15） */
static constexpr float kThreshold = 0.12f;

struct PitchResult {
    /** 基频 Hz；0 = 无明确音高 */
    float hz = 0.0f;
    /** 清晰度 0..1（1-CMNDF 谷深）；无音高时为实测值 */
    float clarity = 0.0f;
    float rms = 0.0f;
};

/**
 * 测一帧单声道 float PCM（-1..1）。
 * scratch 由调用方复用（避免每帧分配）；内部按需扩到 maxLag+1。
 */
inline PitchResult detectPitch(const float *samples, int count,
                               int sample_rate,
                               std::vector<float> &scratch) {
    PitchResult result;
    if (samples == nullptr || count < 512 || sample_rate < 8000) {
        return result;
    }
    double mean = 0.0;
    for (int i = 0; i < count; ++i) mean += samples[i];
    mean /= count;
    double sum_sq = 0.0;
    for (int i = 0; i < count; ++i) {
        const double d = samples[i] - mean;
        sum_sq += d * d;
    }
    result.rms = (float) std::sqrt(sum_sq / count);
    if (result.rms < kMinRms) return result;

    const int min_lag = std::max(2, (int) (sample_rate / kMaxHz));
    const int max_lag =
        std::min(count / 2, (int) (sample_rate / kMinHz));
    if (max_lag <= min_lag) return result;
    if ((int) scratch.size() < max_lag + 1) {
        try {
            scratch.assign((size_t) max_lag + 1, 0.0f);
        } catch (...) {
            return result;
        }
    }
    float *cmndf = scratch.data();
    cmndf[0] = 1.0f;
    // 差分函数 d(τ) 与累积均值归一化一步完成：
    // cmndf(τ) = d(τ) / ((1/τ)·Σ_{j=1..τ} d(j))
    double running_sum = 0.0;
    const int window = count - max_lag;
    for (int lag = 1; lag <= max_lag; ++lag) {
        double diff = 0.0;
        for (int i = 0; i < window; ++i) {
            const double d = (double) (samples[i] - (float) mean) -
                             (double) (samples[i + lag] - (float) mean);
            diff += d * d;
        }
        running_sum += diff;
        cmndf[lag] = running_sum > 0.0
                         ? (float) (diff * lag / running_sum)
                         : 1.0f;
    }
    // 第一个跌破阈值的谷（防倍频：真周期总比它的倍数先出现），
    // 再滑到谷底；没有跌破阈值的谷就取全局最小并要求够深。
    int best_lag = -1;
    for (int lag = min_lag; lag <= max_lag; ++lag) {
        if (cmndf[lag] < kThreshold) {
            while (lag + 1 <= max_lag && cmndf[lag + 1] < cmndf[lag]) ++lag;
            best_lag = lag;
            break;
        }
    }
    if (best_lag < 0) {
        float best = 1.0f;
        for (int lag = min_lag; lag <= max_lag; ++lag) {
            if (cmndf[lag] < best) {
                best = cmndf[lag];
                best_lag = lag;
            }
        }
        if (best_lag < 0 || best > 0.35f) {
            result.clarity = best_lag >= 0 ? 1.0f - best : 0.0f;
            return result;
        }
    }
    result.clarity = std::max(0.0f, std::min(1.0f, 1.0f - cmndf[best_lag]));
    // 抛物线插值细化周期（音分精度靠这一步）
    double refined = best_lag;
    if (best_lag > 1 && best_lag < max_lag) {
        const double a = cmndf[best_lag - 1];
        const double b = cmndf[best_lag];
        const double c = cmndf[best_lag + 1];
        const double denom = a - 2.0 * b + c;
        if (std::fabs(denom) > 1e-12) {
            const double shift = 0.5 * (a - c) / denom;
            if (std::fabs(shift) <= 1.0) refined += shift;
        }
    }
    if (refined <= 0.0) return result;
    result.hz = (float) (sample_rate / refined);
    if (result.hz < kMinHz * 0.9f || result.hz > kMaxHz * 1.1f) {
        result.hz = 0.0f;
    }
    return result;
}

/** Hz → MIDI 音高（69=A4，A4 可调 415..466 供古乐/降调校准） */
inline float hzToMidi(float hz, float a4_hz) {
    if (hz <= 0.0f || a4_hz <= 0.0f || !std::isfinite(hz)) return 0.0f;
    return 69.0f + 12.0f * (float) (std::log(hz / a4_hz) / std::log(2.0));
}

/** 偏离最近半音的音分 -50..+50（正=偏高） */
inline float centsOff(float hz, float a4_hz) {
    const float midi = hzToMidi(hz, a4_hz);
    return (midi - std::round(midi)) * 100.0f;
}

}  // namespace tuner
}  // namespace yieyu

#endif  // YIEYU_TUNER_H
