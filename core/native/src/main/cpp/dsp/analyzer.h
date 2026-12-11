// ---------------------------------------------------------------------------
// 专业频谱/相位分析仪的测量内核（纯 C++17，无 JNI 依赖）。
//
// 频谱柱复用会话已有的 FFT 抽头（yieyu_analyze_bins），这里只补
// 相位/电平这一半：对一窗立体声样本算
//   · 左右峰值 / RMS（dBFS，静音钳到 -120，不报 -inf 给 UI）
//   · 相关系数 correlation（+1 同相单声道，0 无关，-1 反相——
//     单声道兼容性的核心指标，负值说明折叠单声道会抵消）
//   · 声像平衡 balance（-1 全左 .. +1 全右，按 RMS 能量）
//   · 中/侧比 midSideDb（正=中置为主，负=侧信号压过中置）
//   · 波峰因数 crestDb（峰值/RMS，动态余量参考）
//   · 李萨如（goniometer）散点：x=侧、y=中，抽稀到定点数，
//     45° 旋转后竖线=单声道、横线=反相、圆=无关立体声。
// 全部是窗内统计，无状态、无分配；调用方（会话 analyze 线程）
// 节流到 ~15fps，音频线程只往环里写样本，不跑这里。
// ---------------------------------------------------------------------------

#ifndef YIEYU_ANALYZER_H
#define YIEYU_ANALYZER_H

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace yieyu {
namespace analyzer {

struct StereoStats {
    float peak_l_db = -120.0f;
    float peak_r_db = -120.0f;
    float rms_l_db = -120.0f;
    float rms_r_db = -120.0f;
    /** 相关系数 -1..1；静音/单声道素材为 0/1（见 valid） */
    float correlation = 0.0f;
    /** 声像平衡 -1..1（负偏左） */
    float balance = 0.0f;
    /** 中/侧 RMS 比 dB（钳 ±60） */
    float mid_side_db = 0.0f;
    /** 波峰因数 dB（双声道合并峰值/合并 RMS） */
    float crest_db = 0.0f;
    /** 窗内有可测信号（RMS 高于 -80dBFS） */
    bool valid = false;
};

inline float toDb(double linear) {
    if (!(linear > 0.0) || !std::isfinite(linear)) return -120.0f;
    const double db = 20.0 * std::log10(linear);
    return (float) std::max(-120.0, std::min(0.0, db));
}

/**
 * 对交错 PCM16 窗口算相位/电平统计。
 * channels=1 时右声道镜像左声道（相关恒 1、平衡 0，如实是单声道）；
 * channels>2 只取前两声道。frames<=0 返回全默认（valid=false）。
 */
inline StereoStats analyzeStereo(const int16_t *interleaved, int frames,
                                 int channels) {
    StereoStats stats;
    if (interleaved == nullptr || frames <= 0 || channels < 1) return stats;
    double sum_l = 0.0, sum_r = 0.0, sum_lr = 0.0;
    double sum_mid = 0.0, sum_side = 0.0;
    double peak_l = 0.0, peak_r = 0.0;
    for (int i = 0; i < frames; ++i) {
        const double l = (double) interleaved[(size_t) i * channels] / 32768.0;
        const double r = channels >= 2
                             ? (double) interleaved[(size_t) i * channels + 1] /
                                   32768.0
                             : l;
        sum_l += l * l;
        sum_r += r * r;
        sum_lr += l * r;
        const double mid = (l + r) * 0.5;
        const double side = (l - r) * 0.5;
        sum_mid += mid * mid;
        sum_side += side * side;
        peak_l = std::max(peak_l, std::fabs(l));
        peak_r = std::max(peak_r, std::fabs(r));
    }
    const double rms_l = std::sqrt(sum_l / frames);
    const double rms_r = std::sqrt(sum_r / frames);
    const double rms_mid = std::sqrt(sum_mid / frames);
    const double rms_side = std::sqrt(sum_side / frames);
    stats.peak_l_db = toDb(peak_l);
    stats.peak_r_db = toDb(peak_r);
    stats.rms_l_db = toDb(rms_l);
    stats.rms_r_db = toDb(rms_r);
    stats.valid = rms_l > 1e-4 || rms_r > 1e-4;
    if (stats.valid) {
        const double denom = std::sqrt(sum_l * sum_r);
        stats.correlation =
            denom > 0.0
                ? (float) std::max(-1.0, std::min(1.0, sum_lr / denom))
                : 0.0f;
        const double energy = sum_l + sum_r;
        stats.balance =
            energy > 0.0 ? (float) ((sum_r - sum_l) / energy) : 0.0f;
        const double ratio = rms_side > 1e-9 ? rms_mid / rms_side : 1e3;
        stats.mid_side_db =
            (float) std::max(-60.0, std::min(60.0, 20.0 * std::log10(
                                                        std::max(ratio, 1e-3))));
        const double merged_rms = std::sqrt((sum_l + sum_r) / (2.0 * frames));
        const double merged_peak = std::max(peak_l, peak_r);
        stats.crest_db = merged_rms > 1e-9
                             ? (float) std::max(
                                   0.0, 20.0 * std::log10(merged_peak /
                                                          merged_rms))
                             : 0.0f;
    }
    return stats;
}

/**
 * 李萨如散点：从窗口均匀抽稀出至多 max_points 个 (x=侧, y=中) 点，
 * 坐标 -1..1（45° 旋转的 M/S 坐标，竖线=单声道）。
 * @return 实际写入点数（out_xy 长度须 >= 2*max_points）
 */
inline int goniometerPoints(const int16_t *interleaved, int frames,
                            int channels, float *out_xy, int max_points) {
    if (interleaved == nullptr || out_xy == nullptr || frames <= 0 ||
        channels < 1 || max_points <= 0) {
        return 0;
    }
    const int points = std::min(frames, max_points);
    const double step = (double) frames / (double) points;
    for (int i = 0; i < points; ++i) {
        const int index = std::min(frames - 1, (int) (i * step));
        const double l =
            (double) interleaved[(size_t) index * channels] / 32768.0;
        const double r = channels >= 2
                             ? (double) interleaved[(size_t) index * channels +
                                                    1] /
                                   32768.0
                             : l;
        out_xy[i * 2] = (float) ((l - r) * 0.5);
        out_xy[i * 2 + 1] = (float) ((l + r) * 0.5);
    }
    return points;
}

}  // namespace analyzer
}  // namespace yieyu

#endif  // YIEYU_ANALYZER_H
