// 空气感激励器内核（纯 C++17，无 JNI 依赖）：侧链高通取高频，饱和+谱折叠生成谐波混回。
// 补的是听感空气感，不是无损还原——缺失的高频信息造不回来，只能谐波合成相近的亮度。

#ifndef YIEYU_AIR_H
#define YIEYU_AIR_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace yieyu {
namespace air {

/** 侧链高通拐点：只拿 5kHz 以上喂激励器，低频/人声基频不参与生成谐波 */
constexpr float kSidechainHz = 5000.0f;
/** 满强度混回比例上限（评估口径 5-20%）：amount 0..1 线性映射到 0..kMaxMix */
constexpr float kMaxMix = 0.20f;
/** 侧链 makeup：音乐高频电平本就低，不先抬升饱和生成的谐波可忽略 */
constexpr float kSidechainMakeup = 12.0f;
/** 饱和驱动：越大谐波越密，配合减去线性项只留生成部分 */
constexpr float kDrive = 2.5f;
/** 谱折叠（全波整流）分量权重：整流把能量折到二倍频一带，补顶层 */
constexpr float kFoldGain = 6.0f;
/** 动态高频保护阈值：侧链包络到此电平时混回减半，越响退得越多（防刺耳） */
constexpr float kProtectThreshold = 0.22f;
constexpr float kDefaultAmount = 0.5f;

class AirCore {
public:
    static constexpr int kMaxChannels = 8;

    AirCore() = default;
    AirCore(const AirCore &) = delete;
    AirCore &operator=(const AirCore &) = delete;

    /** 创建线程调用。采样率 8k..768k，声道 1..8；失败返回 false。 */
    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        // 低采样率时拐点按比例下移，恒低于 Nyquist 保 RBJ 稳定
        const float sidechain_hz =
            std::min(kSidechainHz, 0.30f * (float) sample_rate);
        // 折叠支路单独取 8kHz 以上：整流翻倍后正好落进 16kHz 以上的缺口
        const float fold_hz = std::min(8000.0f, 0.36f * (float) sample_rate);
        const float fold_out_hz =
            std::min(12000.0f, 0.40f * (float) sample_rate);
        const float wet_hz = std::min(18000.0f, 0.42f * (float) sample_rate);
        sidechain1_ = Biquad::highpass(sample_rate, sidechain_hz);
        sidechain2_ = Biquad::highpass(sample_rate, sidechain_hz);
        fold_side_ = Biquad::highpass(sample_rate, fold_hz);
        fold_hp_ = Biquad::highpass(sample_rate, fold_out_hz);
        wet_lp_ = Biquad::lowpass(sample_rate, wet_hz);
        smooth_alpha_ = onePole(30.0f);   // amount 平滑 ~30ms，开关不咔哒
        attack_alpha_ = onePole(1.0f);    // 保护包络快攻
        release_alpha_ = onePole(90.0f);  // 慢放，防泵动
        clearState();
        return true;
    }

    // ---- 参数（任意线程写，音频线程读，全部无锁）----
    /** 整组下发：amount 非有限整组拒绝保旧值；有限钳到 0..1。 */
    bool setParams(bool enabled, float amount) {
        if (!std::isfinite(amount)) return false;
        amount_.store(clamp(amount, 0.0f, 1.0f), std::memory_order_relaxed);
        enabled_.store(enabled, std::memory_order_relaxed);
        return true;
    }
    bool enabled() const { return enabled_.load(std::memory_order_relaxed); }
    float amount() const { return amount_.load(std::memory_order_relaxed); }

    /** 任意线程可调：只置标志，音频线程在下一块 process 开头清状态 */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    int channels() const { return channels_; }
    int sampleRate() const { return sample_rate_; }

    /** 处理一块交错 PCM16，in == out 与 in != out 均可。关/淡出完成逐字节直通。 */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0 ||
            channels_ < 1) {
            return 0;
        }
        const int frames = sample_count / channels_;
        const int tail = sample_count - frames * channels_;
        if (reset_pending_.exchange(false, std::memory_order_acq_rel)) {
            clearState();
        }
        const float target = enabled() ? amount() : 0.0f;
        if (target <= 0.0f && amount_smooth_ <= 0.0f) {
            if (out != in) {
                std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            }
            return frames;
        }

        for (int f = 0; f < frames; ++f) {
            amount_smooth_ += (target - amount_smooth_) * smooth_alpha_;
            if (target <= 0.0f && amount_smooth_ < 1e-4f) {
                amount_smooth_ = 0.0f;  // 淡出完成：余下帧逐字节直通
                clearState();
                copyFrames(in, out, f, frames);
                break;
            }
            processFrame(in + (size_t) f * channels_,
                         out + (size_t) f * channels_);
        }
        if (tail > 0 && out != in) {
            const size_t offset = (size_t) frames * (size_t) channels_;
            std::memmove(out + offset, in + offset,
                         (size_t) tail * sizeof(int16_t));
        }
        return frames;
    }

private:
    struct Biquad {
        float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f, a1 = 0.0f, a2 = 0.0f;
        float x1[kMaxChannels] = {};
        float x2[kMaxChannels] = {};
        float y1[kMaxChannels] = {};
        float y2[kMaxChannels] = {};

        static Biquad highpass(int sample_rate, float hz) {
            return design(sample_rate, hz, true);
        }
        static Biquad lowpass(int sample_rate, float hz) {
            return design(sample_rate, hz, false);
        }
        static Biquad design(int sample_rate, float hz, bool high) {
            const double w = 2.0 * 3.14159265358979 * (double) hz /
                             (double) sample_rate;
            const double alpha = std::sin(w) / (2.0 * 0.70710678118655);
            const double cos_w = std::cos(w);
            const double a0 = 1.0 + alpha;
            Biquad q;
            q.b0 = (float) ((high ? (1.0 + cos_w) : (1.0 - cos_w)) * 0.5 / a0);
            q.b1 = (float) ((high ? -(1.0 + cos_w) : (1.0 - cos_w)) / a0);
            q.b2 = q.b0;
            q.a1 = (float) (-2.0 * cos_w / a0);
            q.a2 = (float) ((1.0 - alpha) / a0);
            return q;
        }
        float step(int ch, float x) {
            const float y = b0 * x + b1 * x1[ch] + b2 * x2[ch] -
                            a1 * y1[ch] - a2 * y2[ch];
            x2[ch] = x1[ch];
            x1[ch] = x;
            y2[ch] = y1[ch];
            y1[ch] = y;
            return y;
        }
        void clear() {
            std::memset(x1, 0, sizeof(x1));
            std::memset(x2, 0, sizeof(x2));
            std::memset(y1, 0, sizeof(y1));
            std::memset(y2, 0, sizeof(y2));
        }
    };

    void processFrame(const int16_t *src, int16_t *dst) {
        float side[kMaxChannels];
        float peak = 0.0f;
        for (int ch = 0; ch < channels_; ++ch) {
            const float x = (float) src[ch] * (1.0f / 32768.0f);
            side[ch] = sidechain2_.step(ch, sidechain1_.step(ch, x));
            peak = std::max(peak, std::fabs(side[ch]));
        }
        const float alpha = peak > envelope_ ? attack_alpha_ : release_alpha_;
        envelope_ += (peak - envelope_) * alpha;
        if (envelope_ < 1e-12f) envelope_ = 0.0f;  // 防非规格数拖慢
        const float ratio = envelope_ / kProtectThreshold;
        const float protection = 1.0f / (1.0f + ratio * ratio);
        const float mix = amount_smooth_ * kMaxMix * protection;

        for (int ch = 0; ch < channels_; ++ch) {
            const float x = (float) src[ch] * (1.0f / 32768.0f);
            const float s = side[ch];
            // 受控饱和：减去线性项，湿声只含新生成的谐波，不等于高频 EQ 抬升
            const float driven = kSidechainMakeup * s;
            const float harmonic =
                (driven - std::tanh(kDrive * driven) / kDrive) /
                kSidechainMakeup;
            const float fold_source = fold_side_.step(ch, x);
            const float fold =
                fold_hp_.step(ch, std::fabs(fold_source)) * kFoldGain;
            const float wet = wet_lp_.step(ch, harmonic + fold);
            dst[ch] = toI16(softLimit(x + mix * wet));
        }
    }

    void copyFrames(const int16_t *in, int16_t *out, int from, int frames) {
        if (out == in || from >= frames) return;
        const size_t offset = (size_t) from * (size_t) channels_;
        std::memmove(out + offset, in + offset,
                     (size_t) (frames - from) * (size_t) channels_ *
                         sizeof(int16_t));
    }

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
    /** 末端软限幅（同 multiband/expander）：0.85 内线性，tanh 渐近 0.98 */
    static float softLimit(float x) {
        const float ax = std::fabs(x);
        if (ax <= 0.85f) return x;
        const float over = (ax - 0.85f) / 0.13f;
        const float y = 0.85f + 0.13f * std::tanh(over);
        return x < 0.0f ? -y : y;
    }

    void clearState() {
        sidechain1_.clear();
        sidechain2_.clear();
        fold_side_.clear();
        fold_hp_.clear();
        wet_lp_.clear();
        envelope_ = 0.0f;
    }

    int sample_rate_ = 0;
    int channels_ = 0;
    Biquad sidechain1_;
    Biquad sidechain2_;
    Biquad fold_side_;
    Biquad fold_hp_;
    Biquad wet_lp_;
    float smooth_alpha_ = 0.0f;
    float attack_alpha_ = 0.0f;
    float release_alpha_ = 0.0f;

    std::atomic<bool> enabled_{false};
    std::atomic<float> amount_{kDefaultAmount};
    std::atomic<bool> reset_pending_{false};

    float amount_smooth_ = 0.0f;
    float envelope_ = 0.0f;
};

}  // namespace air
}  // namespace yieyu

#endif  // YIEYU_AIR_H
