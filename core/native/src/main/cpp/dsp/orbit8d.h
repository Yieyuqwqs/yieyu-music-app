// ---------------------------------------------------------------------------
// 8D 旋转音效内核（纯 C++17，无 JNI 依赖）：声源绕头一整圈的双耳渲染。
//
// 与环绕「旋转」的区别（不是同一件事换名字）：环绕旋转是整场左右摆动
// （声像在前方扇区内游走，素材的左右关系保留）；8D 是把素材收成一个
// 点声源，让它沿圆形轨道绕过头后——经典 8D 耳机视频的听感。实现用
// 三条真实双耳线索，缺一不可，少了任何一条都只是自动声像（auto-pan）：
//   1. ILD 耳间电平差：等功率声像律，声源在正右时左耳只剩头影漏声；
//   2. ITD 耳间时差：远耳延迟至多约 0.65ms（头宽量级），分数延迟线
//      线性插值，轨道连续移动时不拉链；
//   3. 头影低通：远耳 + 声源在身后时高频被头/耳廓挡掉（一阶低通
//      截止随方位连续变化），这是「在身后」与「在身前同侧」能被
//      区分开的唯一线索，只做左右摆的假 8D 没有这一条。
//
// 信号模型：点声源 = 中置 M=(L+R)/2；侧信号 S 按 (1-0.75·strength)
// 保留一点原声场宽度，避免满强度时整首歌塌成单声道点。输出
//   out = dry·(1-strength) + orbit·strength（凸组合，峰值不涨）。
// strength/speed 逐样本平滑（30ms），拖动/开关不咔哒；方位相位逐
// 样本按当前速度推进，改速度不跳相位。strength 平滑归零或单声道
// 素材（无左右可绕）逐字节直通；>2 声道只处理前两声道。
//
// 线程：configure 创建线程；process 单音频线程、零分配零锁；参数
// 经 atomic 跨线程。延迟线定长成员（覆盖 768k×0.65ms≈500 样本）。
// ---------------------------------------------------------------------------

#ifndef YIEYU_ORBIT8D_H
#define YIEYU_ORBIT8D_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace yieyu {
namespace orbit8d {

class Orbit8dCore {
public:
    static constexpr int kMaxChannels = 8;
    /** 速度范围 Hz：一圈 2..50 秒；默认 0.08（一圈 12.5 秒，经典 8D 节奏） */
    static constexpr float kMinSpeedHz = 0.02f;
    static constexpr float kMaxSpeedHz = 0.5f;
    static constexpr float kDefaultSpeedHz = 0.08f;
    /** 最大耳间时差（秒）：头宽约 17cm / 声速，取 0.65ms */
    static constexpr float kMaxItdSeconds = 0.00065f;

    Orbit8dCore() = default;
    Orbit8dCore(const Orbit8dCore &) = delete;
    Orbit8dCore &operator=(const Orbit8dCore &) = delete;

    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        max_itd_samples_ = kMaxItdSeconds * (float) sample_rate;
        smooth_alpha_ =
            (float) (1.0 - std::exp(-1.0 / (0.030 * (double) sample_rate)));
        clearState();
        return true;
    }

    // ---- 参数（任意线程写，音频线程读）----
    /** 强度 0..1（0=关）；非有限拒绝保持旧值 */
    bool setStrength(float strength) {
        if (!std::isfinite(strength)) return false;
        strength_.store(std::max(0.0f, std::min(1.0f, strength)),
                        std::memory_order_relaxed);
        return true;
    }
    /** 速度 Hz，夹到 [kMinSpeedHz, kMaxSpeedHz]；非有限拒绝 */
    bool setSpeed(float hz) {
        if (!std::isfinite(hz)) return false;
        speed_.store(std::max(kMinSpeedHz, std::min(kMaxSpeedHz, hz)),
                     std::memory_order_relaxed);
        return true;
    }
    float strength() const { return strength_.load(std::memory_order_relaxed); }
    float speed() const { return speed_.load(std::memory_order_relaxed); }
    /** 当前方位角（弧度，0=正前，π/2=正右）；诊断/验证用 */
    float azimuth() const { return (float) phase_; }
    void reset() { reset_pending_.store(true, std::memory_order_release); }
    int channels() const { return channels_; }
    int sampleRate() const { return sample_rate_; }

    /**
     * 交错 PCM16，in==out 就地可。强度归零/单声道逐字节直通。
     * @return 处理帧数；参数非法 0。
     */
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
        const float target = strength();
        if (channels_ < 2 || (target <= 0.0f && strength_smooth_ <= 0.0f)) {
            if (out != in) {
                std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            }
            return frames;
        }
        const double phase_step =
            2.0 * kPi * (double) speed() / (double) sample_rate_;

        for (int f = 0; f < frames; ++f) {
            const int16_t *src = in + (size_t) f * (size_t) channels_;
            int16_t *dst = out + (size_t) f * (size_t) channels_;
            int16_t cur[kMaxChannels];
            for (int ch = 0; ch < channels_; ++ch) cur[ch] = src[ch];

            strength_smooth_ += (target - strength_smooth_) * smooth_alpha_;
            if (target == 0.0f && strength_smooth_ < 5e-4f) {
                strength_smooth_ = 0.0f;
            }
            const float s = strength_smooth_;

            const float left = (float) cur[0] * (1.0f / 32768.0f);
            const float right = (float) cur[1] * (1.0f / 32768.0f);
            const float mid = (left + right) * 0.5f;
            const float side = (left - right) * 0.5f;

            // 点声源进延迟线；两耳按各自 ITD 分数读取
            delay_[write_] = mid;
            const float sin_az = (float) std::sin(phase_);  // +1 正右
            const float cos_az = (float) std::cos(phase_);  // +1 正前
            // 远耳延迟：声源在右时左耳晚到，反之亦然
            const float itd_l = max_itd_samples_ * std::max(0.0f, sin_az);
            const float itd_r = max_itd_samples_ * std::max(0.0f, -sin_az);
            const float src_l = readDelay(itd_l);
            const float src_r = readDelay(itd_r);
            write_ = (write_ + 1) % kDelayCapacity;

            // ILD：等功率律。sin_az=+1（正右）时左耳只剩头影漏声下限
            const float pan = 0.5f * (sin_az + 1.0f);  // 0 左 .. 1 右
            const float gain_r = std::sqrt(pan);
            const float gain_l = std::sqrt(1.0f - pan);
            // 头影低通：耳朝向声源的程度 facing∈[-1,1] 决定截止；
            // 身后（cos_az<0）两耳再整体压一档高频（耳廓线索）
            const float behind = 0.45f + 0.55f * (0.5f * (cos_az + 1.0f));
            const float alpha_l = lpAlpha(-sin_az) * behind;
            const float alpha_r = lpAlpha(sin_az) * behind;
            lp_l_ += alpha_l * (src_l * gain_l - lp_l_);
            lp_r_ += alpha_r * (src_r * gain_r - lp_r_);
            if (!std::isfinite(lp_l_)) lp_l_ = 0.0f;
            if (!std::isfinite(lp_r_)) lp_r_ = 0.0f;

            // 保留一点原侧信号宽度；满强度时剩 25%
            const float width = 1.0f - 0.75f * s;
            const float orbit_l = lp_l_ + side * width;
            const float orbit_r = lp_r_ - side * width;
            dst[0] = toI16(left * (1.0f - s) + orbit_l * s);
            dst[1] = toI16(right * (1.0f - s) + orbit_r * s);
            for (int ch = 2; ch < channels_; ++ch) dst[ch] = cur[ch];

            phase_ += phase_step;
            if (phase_ >= 2.0 * kPi) phase_ -= 2.0 * kPi;
        }
        if (tail > 0 && out != in) {
            const size_t offset = (size_t) frames * (size_t) channels_;
            std::memmove(out + offset, in + offset,
                         (size_t) tail * sizeof(int16_t));
        }
        return frames;
    }

private:
    static constexpr double kPi = 3.14159265358979323846;
    /** 延迟线容量：768k×0.65ms≈500，取 1024 留余量 */
    static constexpr int kDelayCapacity = 1024;

    /** facing=+1 耳正对声源（全通 alpha=1），-1 背对（alpha≈0.06，
     *  44.1k 下截止约 420Hz，头影量级） */
    static float lpAlpha(float facing) {
        const float t = 0.5f * (facing + 1.0f);  // 0..1
        return 0.06f + 0.94f * t * t;
    }

    float readDelay(float delay_samples) const {
        float pos = (float) write_ - delay_samples;
        while (pos < 0.0f) pos += (float) kDelayCapacity;
        const int first = (int) pos % kDelayCapacity;
        const int second = (first + 1) % kDelayCapacity;
        const float frac = pos - std::floor(pos);
        return delay_[first] + (delay_[second] - delay_[first]) * frac;
    }

    static int16_t toI16(float v) {
        if (!std::isfinite(v)) v = 0.0f;
        v = std::max(-1.0f, std::min(1.0f, v));
        return (int16_t) std::lrint(v * 32767.0f);
    }

    void clearState() {
        std::memset(delay_, 0, sizeof(delay_));
        write_ = 0;
        lp_l_ = lp_r_ = 0.0f;
        strength_smooth_ = 0.0f;
        phase_ = 0.0;
    }

    int sample_rate_ = 0;
    int channels_ = 0;
    float max_itd_samples_ = 0.0f;
    float smooth_alpha_ = 0.0f;

    std::atomic<float> strength_{0.0f};
    std::atomic<float> speed_{kDefaultSpeedHz};
    std::atomic<bool> reset_pending_{false};

    float delay_[kDelayCapacity] = {};
    int write_ = 0;
    float lp_l_ = 0.0f;
    float lp_r_ = 0.0f;
    float strength_smooth_ = 0.0f;
    double phase_ = 0.0;
};

}  // namespace orbit8d
}  // namespace yieyu

#endif  // YIEYU_ORBIT8D_H
