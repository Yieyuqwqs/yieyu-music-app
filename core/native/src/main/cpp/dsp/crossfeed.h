// Crossfeed 内核（纯 C++17，无 JNI 依赖）：BS2B 式耳机串音。

#ifndef YIEYU_CROSSFEED_H
#define YIEYU_CROSSFEED_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace yieyu {
namespace crossfeed {

class CrossfeedCore {
public:
    static constexpr int kMaxChannels = 8;
    /** 满强度串音系数 k（见文件头：DC 侧信号剩 1-2k = 30%） */
    static constexpr float kMaxK = 0.35f;
    static constexpr float kCutoffHz = 700.0f;
    static constexpr float kDelayMs = 0.27f;

    CrossfeedCore() = default;
    CrossfeedCore(const CrossfeedCore &) = delete;
    CrossfeedCore &operator=(const CrossfeedCore &) = delete;

    /** 创建线程调用。采样率 8k..768k，声道 1..8；失败返回 false。 */
    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        delay_samples_ = std::max(
            1, (int) std::lrint((double) kDelayMs * (double) sample_rate / 1000.0));
        // 一阶低通：alpha = 1 - exp(-2π fc / sr)，DC 增益恒 1
        lp_alpha_ = (float) (1.0 - std::exp(-2.0 * kPi * (double) kCutoffHz /
                                             (double) sample_rate));
        // strength 平滑：逐样本一阶，tau 30ms，开关/拖动不咔哒
        smooth_alpha_ =
            (float) (1.0 - std::exp(-1.0 / (0.030 * (double) sample_rate)));
        clearState();
        return true;
    }

    // ---- 参数（任意线程写，音频线程读，全部无锁）----
    /** strength 夹到 0..1；NaN/±Inf 拒绝并保持旧值 */
    bool setStrength(float strength) {
        if (!std::isfinite(strength)) return false;
        strength_.store(std::max(0.0f, std::min(1.0f, strength)),
                        std::memory_order_relaxed);
        return true;
    }
    float strength() const { return strength_.load(std::memory_order_relaxed); }

    /** 任意线程可调：只置标志，音频线程在下一块 process 开头真正清状态 */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    /** 串音延迟样本数（诊断/验证用） */
    int delaySamples() const { return delay_samples_; }
    int channels() const { return channels_; }
    int sampleRate() const { return sample_rate_; }

    /** 处理一块交错 PCM16，in == out（就地）与 in != out 均可。 */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0 || channels_ < 1) {
            return 0;
        }
        const int frames = sample_count / channels_;
        const int tail = sample_count - frames * channels_;
        if (reset_pending_.exchange(false, std::memory_order_acq_rel)) clearState();

        const float target = strength();
        if (channels_ < 2 || (target <= 0.0f && strength_smooth_ <= 0.0f)) {
            if (out != in) std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }

        for (int f = 0; f < frames; ++f) {
            const int16_t *src = in + (size_t) f * (size_t) channels_;
            int16_t *dst = out + (size_t) f * (size_t) channels_;
            // 先整帧读入再写出：就地处理不踩自己的输入；>2 声道原样搬运
            int16_t cur[kMaxChannels];
            for (int ch = 0; ch < channels_; ++ch) cur[ch] = src[ch];

            strength_smooth_ += (target - strength_smooth_) * smooth_alpha_;
            if (target == 0.0f && strength_smooth_ < 5e-4f) strength_smooth_ = 0.0f;
            if (target == 1.0f && strength_smooth_ > 0.9995f) strength_smooth_ = 1.0f;

            const float left = (float) cur[0] * (1.0f / 32768.0f);
            const float right = (float) cur[1] * (1.0f / 32768.0f);
            const float side = (left - right) * 0.5f;

            // 延迟线先读后写：读到的是 delay_samples_ 帧前的侧信号
            const float delayed = delay_line_[delay_pos_];
            delay_line_[delay_pos_] = side;
            delay_pos_ = (delay_pos_ + 1) % delay_samples_;

            lp_state_ += (delayed - lp_state_) * lp_alpha_;
            if (lp_state_ < 1e-18f && lp_state_ > -1e-18f) lp_state_ = 0.0f;
            if (!std::isfinite(lp_state_)) lp_state_ = 0.0f;

            const float cross = 2.0f * kMaxK * strength_smooth_ * lp_state_;
            if (cross == 0.0f) {
                // 中置/单声道内容侧信号为零：逐字节原样，连量化往返都不引入
                dst[0] = cur[0];
                dst[1] = cur[1];
            } else {
                dst[0] = toI16(left - cross);
                dst[1] = toI16(right + cross);
            }
            for (int ch = 2; ch < channels_; ++ch) dst[ch] = cur[ch];
        }
        if (tail > 0 && out != in) {
            const size_t offset = (size_t) frames * (size_t) channels_;
            std::memmove(out + offset, in + offset, (size_t) tail * sizeof(int16_t));
        }
        return frames;
    }

private:
    static constexpr double kPi = 3.14159265358979323846;
    /** 延迟线上限：768k × 0.27ms ≈ 208 样本，留余量取 256 */
    static constexpr int kMaxDelaySamples = 256;

    static int16_t toI16(float v) {
        if (!std::isfinite(v)) v = 0.0f;
        v = std::max(-1.0f, std::min(1.0f, v));
        return (int16_t) std::lrint(v * 32767.0f);
    }

    /** 仅音频线程（或 configure 时）调用 */
    void clearState() {
        std::memset(delay_line_, 0, sizeof(delay_line_));
        delay_pos_ = 0;
        lp_state_ = 0.0f;
        strength_smooth_ = 0.0f;
    }

    // ---- 配置（configure 后不变）----
    int sample_rate_ = 0;
    int channels_ = 0;
    int delay_samples_ = 1;
    float lp_alpha_ = 0.0f;
    float smooth_alpha_ = 0.0f;

    // ---- 跨线程参数 ----
    std::atomic<float> strength_{0.0f};
    std::atomic<bool> reset_pending_{false};

    // ---- 音频线程独占状态（定长成员，热路径零分配）----
    float delay_line_[kMaxDelaySamples] = {};
    int delay_pos_ = 0;
    float lp_state_ = 0.0f;
    float strength_smooth_ = 0.0f;
};

}  // namespace crossfeed
}  // namespace yieyu

#endif  // YIEYU_CROSSFEED_H
