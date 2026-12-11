// ---------------------------------------------------------------------------
// Crossfeed 内核（纯 C++17，无 JNI 依赖）：BS2B 式耳机串音。
//
// 原理：扬声器听音时左耳也能听到右声道（经头部遮挡低通 + 约 0.27ms
// 延迟），耳机没有这条路径，极端左右分离的录音听起来「在脑子里」。
// Crossfeed 人工补上：对侧信号低通（700Hz 一阶 IIR）+ 延迟后混入本侧。
//
// 实现不用教科书的 L' = L + k·LP(R_d) 直写，而用等价的中/侧分解：
//   M = (L + R) / 2，S = (L - R) / 2
//   L' = L - 2k·LP(S_d)，R' = R + 2k·LP(S_d)
// 这正是「直达声做补偿 D(z) = 1 - k·LP(z)z^-d」的交叉馈送网络，
// 好处是根因级的：
//   · 中置内容（L == R，含单声道素材）S 恒为 0，输出与输入恒等，
//     不像未补偿的 BS2B 那样给中置低频 +4dB 左右的隆起；
//   · 低频侧信号被压向中置（DC 处 S' = (1 - 2k)·S），高频 LP 衰减
//     后 S' 回到 S——只收窄低频声像，不动高频分离度；
//   · 总能量只减不增（|S'| <= |S| 的稳态意义下），不引入削波风险。
//
// 参数：strength 0..1 映射 k = strength · 0.35。满强度 DC 侧信号剩
// 30%，与 BS2B 默认档（feed 4.5dB，未补偿式 (1-k)/(1+k) ≈ 0.25）
// 同量级；弱/中/强三档由 UI 映射到 0.35/0.65/1.0。
// 延迟 0.27ms（BS2B 同款量级，约 30° 扬声器摆位的耳间时差），
// 按采样率取整样本；低通截止 700Hz（BS2B 默认）。
//
// 线程与实时性：configure 只在创建线程调用；process 单音频线程调用；
// strength / reset 经 atomic 跨线程传递，无锁；延迟线在 configure 时
// 按采样率定长（成员数组上限覆盖 768k），process 内零分配零锁。
// strength 平滑后归零、或声道 <2（单声道无左右差可串）：逐字节直通。
// 声道 >2 时只串前两声道，其余原样（会话实际只喂 1/2 声道）。
// 延迟：直达声 0 延迟，串音路径 0.27ms；不引入整链延迟。
// ---------------------------------------------------------------------------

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

    /**
     * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
     * @param sample_count 样本总数（= 帧数 × 声道数；非整帧尾巴原样透传）
     * @return 处理的帧数；参数非法返回 0（调用方回退）
     * strength 归零且平滑完成、或单声道：逐字节直通。
     * 单音频线程调用，零分配零锁。
     */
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
