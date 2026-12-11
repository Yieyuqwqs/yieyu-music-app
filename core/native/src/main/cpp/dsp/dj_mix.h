// ---------------------------------------------------------------------------
// DJ 双碟混音台的混音数学（纯 C++17，无状态）：交叉推子增益律 +
// BPM 对齐。两台 deck 的真实混音由系统音频混音器完成（各自的
// ExoPlayer 音量即推子增益），这里保证增益律是对的：
//   · 等功率交叉淡化：gA=cos(θ), gB=sin(θ), θ=(x+1)·π/4，
//     中点两边各 -3dB、总功率恒定——线性律中点会凹 -6dB 听感塌陷，
//     这是 DJ 推子与普通音量交叉淡化的根本区别；
//   · BPM 同步比：把 B 碟速度比调到 bpmA/bpmB，钳在 ±8% 推子
//     行程内，超程如实报不可达（不假装对齐了）；
//   · 有效 BPM = 原 BPM × 速度比（推子 % 与 BPM 显示同源换算）。
// ---------------------------------------------------------------------------

#ifndef YIEYU_DJ_MIX_H
#define YIEYU_DJ_MIX_H

#include <algorithm>
#include <cmath>

namespace yieyu {
namespace dj {

/** 推子行程：±8%（标准 DJ tempo fader 量程） */
static constexpr float kMaxTempoPercent = 8.0f;

struct CrossfadeGains {
    float gain_a = 1.0f;
    float gain_b = 0.0f;
};

/** x=-1 全 A，x=+1 全 B，x=0 等功率中点（各约 0.707）。非有限回中点。 */
inline CrossfadeGains crossfadeGains(float x) {
    if (!std::isfinite(x)) x = 0.0f;
    x = std::max(-1.0f, std::min(1.0f, x));
    const double angle = ((double) x + 1.0) * 3.14159265358979323846 / 4.0;
    CrossfadeGains gains;
    gains.gain_a = (float) std::cos(angle);
    gains.gain_b = (float) std::sin(angle);
    return gains;
}

struct SyncResult {
    /** 应设的速度比（已钳 ±8%） */
    float ratio = 1.0f;
    /** true = 行程内真对齐；false = 超程，只能贴到行程边缘 */
    bool reachable = false;
    /** 对齐后 B 的有效 BPM（超程时为边缘值，如实显示差多少） */
    float effective_bpm = 0.0f;
};

/** 把 B 对齐到 A：ratio = bpm_a / bpm_b。任一 BPM 未知（<=0）返回不可达。 */
inline SyncResult syncRatio(float bpm_a, float bpm_b) {
    SyncResult result;
    if (!std::isfinite(bpm_a) || !std::isfinite(bpm_b) || bpm_a <= 0.0f ||
        bpm_b <= 0.0f) {
        return result;
    }
    const float wanted = bpm_a / bpm_b;
    const float lo = 1.0f - kMaxTempoPercent / 100.0f;
    const float hi = 1.0f + kMaxTempoPercent / 100.0f;
    result.ratio = std::max(lo, std::min(hi, wanted));
    result.reachable = wanted >= lo && wanted <= hi;
    result.effective_bpm = bpm_b * result.ratio;
    return result;
}

/** 推子百分比（-8..+8）→ 速度比；非有限回 1。 */
inline float percentToRatio(float percent) {
    if (!std::isfinite(percent)) return 1.0f;
    const float clamped =
        std::max(-kMaxTempoPercent, std::min(kMaxTempoPercent, percent));
    return 1.0f + clamped / 100.0f;
}

/** 速度比 → 推子百分比（显示用）。 */
inline float ratioToPercent(float ratio) {
    if (!std::isfinite(ratio) || ratio <= 0.0f) return 0.0f;
    return (ratio - 1.0f) * 100.0f;
}

/** 两碟有效 BPM 差（B-A）；任一未知返回 0 且调用方看 bpm 是否已知。 */
inline float bpmDelta(float bpm_a, float ratio_a, float bpm_b, float ratio_b) {
    if (bpm_a <= 0.0f || bpm_b <= 0.0f || !std::isfinite(ratio_a) ||
        !std::isfinite(ratio_b)) {
        return 0.0f;
    }
    return bpm_b * ratio_b - bpm_a * ratio_a;
}

}  // namespace dj
}  // namespace yieyu

#endif  // YIEYU_DJ_MIX_H
