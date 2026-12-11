// ---------------------------------------------------------------------------
// 动态范围扩展器（expander）内核（纯 C++17，无 JNI 依赖）。
//
// 两种模式（同一套包络检测，增益曲线镜像）：
//   · 向下扩展（downward）：阈值以下的信号被进一步压低，
//     输出 dB = 阈值 + (输入 - 阈值) × ratio（ratio>1 时斜率更陡），
//     用来压低底噪/混响尾巴、恢复被压扁的动态下限。
//     最大衰减封顶 30dB：不做硬门限（gate），静音段不会被抽吸到
//     完全无声，也不会因为包络贴零而产生爆音。
//   · 向上扩展（upward）：阈值以上的信号被抬高，
//     输出 dB = 阈值 + (输入 - 阈值) × ratio，
//     用来给被压缩过的录音恢复冲击感。最大增益封顶 +12dB，
//     末端软限幅（0.85 内线性、tanh 渐近 0.98，同 multiband.h）
//     保证抬高后不硬削波。
//   两种模式都是 6dB 软拐点：阈值 ±3dB 内增益曲线二次平滑接入，
//   信号在阈值附近徘徊时不会咔哒切换。
//   ratio = 1 时增益恒为 0dB（逐样本原样），是「开了但不扩展」。
//
// 与多段压缩的共存关系（会话层顺序：EQ → 本模块 → 多段压缩 → 混响）：
//   先扩展再压缩：向下扩展先把底噪压下去，多段压缩的 makeup 增益与
//   激励器就不会把底噪一起抬起来；向上扩展抬起的峰值由多段压缩的
//   软限幅兜底。两者可以同时开，但作用方向相反——多段压缩压小动态、
//   本模块放大动态，同时拉满会互相抵消并可能泵动，界面如实标注，
//   不做互斥假开关。
//
// 包络：声道联动峰值检测（取各声道绝对值最大，立体声像不漂移），
//   attack = 包络上升速度、release = 包络回落速度（ms，可调）。
//   向下扩展时 release 决定「信号变小后增益多快关小」，太快会抽吸；
//   向上扩展时 attack 决定「峰值来了增益多快抬起」。
//   参数目标在音频线程逐帧一阶平滑（~8ms），拖推子不拉链。
//
// 线程与实时性（与 multiband.h 同纪律）：
//   · configure 只在创建线程调用；process 单音频线程调用；
//   · 全部参数经 atomic 跨线程传递，无锁；
//   · 状态定长（声道 ≤8），process 零分配、零锁、零系统调用；
//   · 关闭时逐字节直通（memcpy），会话层更是完全不调用本内核；
//   · 启用上升沿清包络状态（关闭期间状态是旧音频的，留着会串音）。
// ---------------------------------------------------------------------------

#ifndef YIEYU_EXPANDER_H
#define YIEYU_EXPANDER_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace yieyu {
namespace expander {

constexpr int kModeDownward = 0;
constexpr int kModeUpward = 1;

/** 向下扩展最大衰减（dB）：封顶防抽吸成硬门限 */
constexpr float kMaxAttenuationDb = 30.0f;
/** 向上扩展最大增益（dB）：封顶 + 软限幅防爆音 */
constexpr float kMaxBoostDb = 12.0f;

struct Params {
    int mode = kModeDownward;
    float threshold_db = -24.0f;  // -60..0
    float ratio = 2.0f;           // 1..10（1 = 不扩展）
    float attack_ms = 5.0f;       // 0.1..100
    float release_ms = 150.0f;    // 10..1000
};

class ExpanderCore {
public:
    static constexpr int kMaxChannels = 8;

    ExpanderCore() = default;
    ExpanderCore(const ExpanderCore &) = delete;
    ExpanderCore &operator=(const ExpanderCore &) = delete;

    /** 创建线程调用。采样率 8k..768k，声道 1..8；失败返回 false。 */
    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        param_alpha_ = onePole(8.0f);  // 推子目标平滑 ~8ms
        clearState();
        snapParamsToTargets();
        return true;
    }

    // ---- 参数（任意线程写，音频线程读，全部无锁）----
    void setEnabled(bool enabled) {
        enabled_.store(enabled, std::memory_order_relaxed);
    }
    bool enabled() const { return enabled_.load(std::memory_order_relaxed); }

    /**
     * 整组参数一次下发：任一非有限值或模式非法整组拒绝并保持旧值；
     * 有限值钳到合法区间（阈值 -60..0dB、比率 1..10、
     * attack 0.1..100ms、release 10..1000ms）。
     */
    bool setParams(const Params &params) {
        if (params.mode != kModeDownward && params.mode != kModeUpward) {
            return false;
        }
        if (!std::isfinite(params.threshold_db) ||
            !std::isfinite(params.ratio) ||
            !std::isfinite(params.attack_ms) ||
            !std::isfinite(params.release_ms)) {
            return false;
        }
        mode_target_.store(params.mode, std::memory_order_relaxed);
        threshold_target_.store(clamp(params.threshold_db, -60.0f, 0.0f),
                                std::memory_order_relaxed);
        ratio_target_.store(clamp(params.ratio, 1.0f, 10.0f),
                            std::memory_order_relaxed);
        attack_target_.store(clamp(params.attack_ms, 0.1f, 100.0f),
                             std::memory_order_relaxed);
        release_target_.store(clamp(params.release_ms, 10.0f, 1000.0f),
                              std::memory_order_relaxed);
        return true;
    }

    /** 读回当前目标参数（UI/自检用） */
    void params(Params *out) const {
        if (out == nullptr) return;
        out->mode = mode_target_.load(std::memory_order_relaxed);
        out->threshold_db = threshold_target_.load(std::memory_order_relaxed);
        out->ratio = ratio_target_.load(std::memory_order_relaxed);
        out->attack_ms = attack_target_.load(std::memory_order_relaxed);
        out->release_ms = release_target_.load(std::memory_order_relaxed);
    }

    /** 任意线程可调：只置标志，音频线程在下一块 process 开头清状态 */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    int channels() const { return channels_; }
    int sampleRate() const { return sample_rate_; }

    /**
     * 增益曲线（纯函数，主机测试直接验）：给定包络电平 dB 与参数，
     * 返回应施加的增益 dB（向下 ≤0、向上 ≥0，均已封顶）。
     * 软拐点宽 6dB，公式见文件头。
     */
    static float gainDbForLevel(float level_db, int mode, float threshold_db,
                                float ratio) {
        if (!std::isfinite(level_db) || !std::isfinite(threshold_db) ||
            !std::isfinite(ratio) || ratio <= 1.0f) {
            return 0.0f;
        }
        constexpr float kKnee = 6.0f;
        const float slope = ratio - 1.0f;
        const float over = level_db - threshold_db;
        float gain_db = 0.0f;
        if (mode == kModeUpward) {
            if (over >= kKnee * 0.5f) {
                gain_db = slope * over;
            } else if (over > -kKnee * 0.5f) {
                const float t = over + kKnee * 0.5f;  // 0..kKnee
                gain_db = slope * t * t / (2.0f * kKnee);
            }
            return std::min(gain_db, kMaxBoostDb);
        }
        // 向下扩展（默认模式；非法模式在 setParams 已拒绝）
        if (over <= -kKnee * 0.5f) {
            gain_db = slope * over;  // over 为负 → 衰减
        } else if (over < kKnee * 0.5f) {
            const float t = kKnee * 0.5f - over;  // 0..kKnee
            gain_db = -slope * t * t / (2.0f * kKnee);
        }
        return std::max(gain_db, -kMaxAttenuationDb);
    }

    /**
     * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
     * @return 处理的帧数；参数非法返回 0（调用方回退）。
     * 关闭时逐字节直通；增益恰为 0dB 的帧逐样本原样拷贝
     * （阈值以上信号一个样本都不改，不经 float 往返舍入）。
     * 单音频线程调用，零分配零锁。
     */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0 ||
            channels_ < 1) {
            return 0;
        }
        const int frames = sample_count / channels_;
        const int tail = sample_count - frames * channels_;
        if (!enabled_.load(std::memory_order_relaxed)) {
            was_enabled_ = false;
            if (out != in) {
                std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            }
            return frames;
        }
        if (!was_enabled_ ||
            reset_pending_.exchange(false, std::memory_order_acq_rel)) {
            clearState();
            snapParamsToTargets();
            was_enabled_ = true;
        }

        for (int f = 0; f < frames; ++f) {
            smoothParams();

            float peak = 0.0f;
            for (int ch = 0; ch < channels_; ++ch) {
                const float x = (float) in[(size_t) f * channels_ + ch] *
                                (1.0f / 32768.0f);
                peak = std::max(peak, std::fabs(x));
            }
            const float alpha = peak > envelope_ ? attack_alpha_
                                                 : release_alpha_;
            envelope_ += (peak - envelope_) * alpha;
            if (envelope_ < 1e-12f) envelope_ = 0.0f;  // 防非规格数拖慢

            const float env_db = 20.0f * std::log10(envelope_ + 1e-9f);
            const float gain_db =
                gainDbForLevel(env_db, mode_, threshold_db_, ratio_);
            if (gain_db == 0.0f) {
                // 增益为 1：逐样本原样（向下模式阈值以上、ratio=1 时）
                if (out != in) {
                    std::memmove(out + (size_t) f * channels_,
                                 in + (size_t) f * channels_,
                                 (size_t) channels_ * sizeof(int16_t));
                }
                continue;
            }
            const float gain = std::pow(10.0f, gain_db / 20.0f);
            for (int ch = 0; ch < channels_; ++ch) {
                const size_t idx = (size_t) f * channels_ + ch;
                float y = (float) in[idx] * (1.0f / 32768.0f) * gain;
                // 只有向上扩展可能把信号推过满幅；向下纯衰减不碰限幅，
                // 保证阈值附近样本不被软限幅悄悄改形
                if (mode_ == kModeUpward) y = softLimit(y);
                out[idx] = toI16(y);
            }
        }
        if (tail > 0 && out != in) {
            const size_t offset = (size_t) frames * (size_t) channels_;
            std::memmove(out + offset, in + offset,
                         (size_t) tail * sizeof(int16_t));
        }
        return frames;
    }

private:
    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
    float onePole(float ms) const {
        return (float) (1.0 - std::exp(-1.0 / ((double) sample_rate_ *
                                                (double) ms * 0.001)));
    }
    static int16_t toI16(float v) {
        if (!(v == v)) v = 0.0f;  // NaN 兜底
        v = clamp(v, -1.0f, 1.0f);
        return (int16_t) std::lrint(v * 32767.0f);
    }
    /** 末端软限幅（同 multiband.h）：0.85 内线性，tanh 渐近 0.98 */
    static float softLimit(float x) {
        const float ax = std::fabs(x);
        if (ax <= 0.85f) return x;
        const float over = (ax - 0.85f) / 0.13f;
        const float y = 0.85f + 0.13f * std::tanh(over);
        return x < 0.0f ? -y : y;
    }

    void clearState() { envelope_ = 0.0f; }

    void snapParamsToTargets() {
        mode_ = mode_target_.load(std::memory_order_relaxed);
        threshold_db_ = threshold_target_.load(std::memory_order_relaxed);
        ratio_ = ratio_target_.load(std::memory_order_relaxed);
        attack_ms_ = attack_target_.load(std::memory_order_relaxed);
        release_ms_ = release_target_.load(std::memory_order_relaxed);
        attack_alpha_ = onePole(attack_ms_);
        release_alpha_ = onePole(release_ms_);
    }

    void smoothParams() {
        // 模式是离散量直接切换：增益曲线本身连续（软拐点），
        // 且包络状态保留，切换只有增益走向变化、没有样本跳变
        mode_ = mode_target_.load(std::memory_order_relaxed);
        threshold_db_ +=
            (threshold_target_.load(std::memory_order_relaxed) -
             threshold_db_) * param_alpha_;
        ratio_ += (ratio_target_.load(std::memory_order_relaxed) - ratio_) *
                  param_alpha_;
        const float attack_ms =
            attack_target_.load(std::memory_order_relaxed);
        const float release_ms =
            release_target_.load(std::memory_order_relaxed);
        if (attack_ms != attack_ms_) {
            attack_ms_ += (attack_ms - attack_ms_) * param_alpha_;
            attack_alpha_ = onePole(attack_ms_);
        }
        if (release_ms != release_ms_) {
            release_ms_ += (release_ms - release_ms_) * param_alpha_;
            release_alpha_ = onePole(release_ms_);
        }
    }

    // ---- 配置（configure 后不变）----
    int sample_rate_ = 0;
    int channels_ = 0;
    float param_alpha_ = 0.0f;

    // ---- 跨线程参数（默认向下扩展 -24dB / 2:1，关）----
    std::atomic<bool> enabled_{false};
    std::atomic<int> mode_target_{kModeDownward};
    std::atomic<float> threshold_target_{-24.0f};
    std::atomic<float> ratio_target_{2.0f};
    std::atomic<float> attack_target_{5.0f};
    std::atomic<float> release_target_{150.0f};
    std::atomic<bool> reset_pending_{false};

    // ---- 音频线程独占状态 ----
    float envelope_ = 0.0f;
    int mode_ = kModeDownward;
    float threshold_db_ = -24.0f;
    float ratio_ = 2.0f;
    float attack_ms_ = 5.0f;
    float release_ms_ = 150.0f;
    float attack_alpha_ = 0.0f;
    float release_alpha_ = 0.0f;
    bool was_enabled_ = false;
};

}  // namespace expander
}  // namespace yieyu

#endif  // YIEYU_EXPANDER_H
