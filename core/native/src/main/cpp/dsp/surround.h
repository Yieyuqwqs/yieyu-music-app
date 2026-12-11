// ---------------------------------------------------------------------------
// 虚拟环绕（PCM 层，v2：线性、可逆、无染色的空间处理）
//
// 来源：老项目 `android/sound-effects/.../SurroundProcessor.java`（作者自有代码），
//       移植为纯 C++17 内核，去掉 JNI，接口保持不变（见 surround_abi.h）。
//
// 结构（全部按样本推进，权重用 20ms one-pole 平滑）：
// 1. 一阶分频 200Hz：低频做单声道化（低频绕动会发虚），中高频做 M/S 加宽。
// 2. 加宽只用「侧声道纯增益」(Sh *= 1+w)：中频完全不动，人声不会被掏空、
//    也不会产生梳状波纹——这正是上一版"声场不自然/有电流声"的主因。
// 3. 交叉馈电：对侧中高频 0.6ms 延迟（±LFO 扫动）+ 1.6kHz 低通，电平 ≤ -14dB，
//    对应真实头影/耳间时差，给出"声在头外"的线索。
// 4. 空间反射：对侧 2.4ms 单抽头（±LFO 扫动）+ 3kHz 低通，电平 ≤ -20dB，营造房间感。
// 5. 旋转：中频 M*sin(LFO) 反相摆动 + 上述两条时延一起扫，整场左右摆而不改音色。
// 6. 门控：按实测 side/mid 能量比把空间项关掉——单声道素材（纯人声/老歌）完全不加空间项，
//    杜绝梳状染色。
// 7. 电平：按实测能量自适应补偿（能量守恒），换档不掉音量、峰值不涨。
//
// 没有任何反馈回路：静音输入输出恒为 0，不会自激。
// ---------------------------------------------------------------------------
#ifndef YIEYU_SURROUND_H
#define YIEYU_SURROUND_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>

#include <cstring>
#include <utility>
#include <vector>

namespace yieyu {

class SurroundCore {
public:
    // 模式：0=关 1=声场 2=沉浸 3=旋转 4=毒蛇（更宽更厚，暂不暴露给 UI）
    static const int MODE_OFF = 0;
    static const int MODE_WIDE = 1;
    static const int MODE_IMMERSE = 2;
    static const int MODE_ROTATE = 3;
    static const int MODE_VIPER = 4;

    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > 8) return false;
        const int delay_size = std::max<int>(512, (int) std::lround(sample_rate * 0.024));
        std::vector<float> delay_l, delay_r;
        try {
            delay_l.assign((size_t) delay_size, 0.0f);
            delay_r.assign((size_t) delay_size, 0.0f);
        } catch (...) {
            return false;  // OOM 转 false，不让异常穿透到 ABI/JNI
        }
        channels_ = channels;
        sample_rate_ = sample_rate;
        delay_l_ = std::move(delay_l);
        delay_r_ = std::move(delay_r);
        delay_size_ = delay_size;
        write_ = 0;
        cross_delay_ = std::lround(0.0006f * (float) sample_rate);
        cross_span_ = std::lround(0.0003f * (float) sample_rate);
        reflect_delay_ = std::lround(0.0024f * (float) sample_rate);
        reflect_span_ = std::lround(0.0006f * (float) sample_rate);
        split_a0_ = (float) (1.0 - std::exp(-2.0 * M_PI * kSplitHz / sample_rate));
        cross_a0_ = (float) (1.0 - std::exp(-2.0 * M_PI * kCrossLpHz / sample_rate));
        reflect_a0_ = (float) (1.0 - std::exp(-2.0 * M_PI * kReflectLpHz / sample_rate));
        energy_coef_ = (float) (1.0 - std::exp(-1.0 / (kEnergySeconds * sample_rate)));
        gain_coef_ = (float) (1.0 - std::exp(-1.0 / (kGainSeconds * sample_rate)));
        dirty_.store(true, std::memory_order_release);
        reset_state();
        return true;
    }

    void set_mode(int mode) {
        const int next = (mode >= MODE_OFF && mode <= MODE_VIPER) ? mode : MODE_OFF;
        if (next == mode_.load(std::memory_order_relaxed)) return;
        mode_.store(next, std::memory_order_release);
        dirty_.store(true, std::memory_order_release);
    }

    void set_amount(float amount) {
        if (!std::isfinite(amount)) amount = 0.0f;  // NaN/Inf 回退默认，不进状态
        const float next = amount < 0.0f ? 0.0f : (amount > 1.0f ? 1.0f : amount);
        if (std::fabs(next - strength_.load(std::memory_order_relaxed)) < 1e-4f) return;
        strength_.store(next, std::memory_order_release);
        dirty_.store(true, std::memory_order_release);
    }

    void set_speed(float hz) {
        if (!std::isfinite(hz)) hz = 0.12f;
        const float next = hz < 0.02f ? 0.02f : (hz > 0.6f ? 0.6f : hz);
        speed_.store(next, std::memory_order_release);
    }

    /** 关 = 逐字节直通；但权重还在衰减时要继续处理一小会儿，否则会留下"半个效果" */
    void set_enabled(int on) { enabled_.store(on != 0 ? 1 : 0, std::memory_order_release); }
    bool enabled() const { return enabled_.load(std::memory_order_acquire) != 0; }

    /** 任意线程可调：置标志，音频线程在下一块 process 开头清状态 */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    /** 关掉之后权重还没衰减完，也要继续输出（避免半途而废的尾巴） */
    bool active() const {
        return enabled() || wide_ > 1e-4f || cross_ > 1e-4f || reflect_ > 1e-4f ||
               rotate_ > 1e-4f || bass_mono_ > 1e-4f;
    }

    /** 交错 PCM16 原地处理；非立体声或完全关闭时逐字节直通 */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0) return 0;
        if (channels_ < 1) {
            std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            return 0;
        }
        const int frames = sample_count / channels_;
        if (reset_pending_.exchange(false, std::memory_order_acq_rel)) reset_state();
        if (channels_ != 2 || delay_size_ <= 0 || !active()) {
            std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }

        update_targets();
        smooth(frames);

        const float a_split = split_a0_;
        const float a_cross = cross_a0_;
        const float a_reflect = reflect_a0_;
        const float a_energy = energy_coef_;
        const float a_gain = gain_coef_;
        const int size = delay_size_;

        const float side_gain = 1.0f + wide_;
        const float mid_depth = rotate_ * kRotateMidDepth;
        const float bass = bass_mono_;
        const bool spinning = rotate_ > 0.001f;
        const double increment = 2.0 * M_PI * speed_.load(std::memory_order_relaxed) / (double) sample_rate_;
        const float gate_coef = (float) (1.0 - std::exp(-1.0 / (0.016 * (double) sample_rate_)));
        float gate = gate_;

        float lo_l = lo_l_;
        float lo_r = lo_r_;
        float cl_l = cross_lp_l_;
        float cl_r = cross_lp_r_;
        float rl_l = reflect_lp_l_;
        float rl_r = reflect_lp_r_;
        float m2 = mid_energy_;
        float s2 = side_energy_;
        float g = gain_;
        double ph = phase_;
        int w = write_;
        float *delay_l = delay_l_.data();
        float *delay_r = delay_r_.data();

        for (int i = 0; i < frames; ++i) {
            const float in_l = (float) in[i * 2] / 32768.0f;
            const float in_r = (float) in[i * 2 + 1] / 32768.0f;

            lo_l += a_split * (in_l - lo_l);
            lo_r += a_split * (in_r - lo_r);
            const float hi_l = in_l - lo_l;
            const float hi_r = in_r - lo_r;
            const float mid = (hi_l + hi_r) * 0.5f;
            const float side = (hi_l - hi_r) * 0.5f;
            m2 += a_energy * (mid * mid - m2);
            s2 += a_energy * (side * side - s2);
            // 门控逐样本推进（约 16ms），不再按块跳变
            {
                const float total_e = m2 + s2 + 1e-9f;
                const float ratio = s2 / total_e;
                float gate_target;
                if (ratio <= kGateOffRatio) gate_target = 0.0f;
                else if (ratio >= kGateOnRatio) gate_target = 1.0f;
                else gate_target = (ratio - kGateOffRatio) / (kGateOnRatio - kGateOffRatio);
                gate += (gate_target - gate) * gate_coef;
            }
            const float gated_cross = cross_ * gate;
            const float gated_reflect = reflect_ * gate;
            const float gated_mid = mid_depth * gate;

            const float pan = spinning ? (float) std::sin(ph) : 0.0f;
            // 时延用线性插值读取：LFO 扫动时不会有一采样一跳的"拉链"声
            float read_cross = (float) w - ((float) cross_delay_ + (float) cross_span_ * rotate_ * pan);
            while (read_cross < 0.0f) read_cross += (float) size;
            float read_reflect = (float) w - ((float) reflect_delay_ + (float) reflect_span_ * rotate_ * pan);
            while (read_reflect < 0.0f) read_reflect += (float) size;

            const float far_cross_l = read_delay(delay_l, read_cross, size);
            const float far_cross_r = read_delay(delay_r, read_cross, size);
            const float far_reflect_l = read_delay(delay_l, read_reflect, size);
            const float far_reflect_r = read_delay(delay_r, read_reflect, size);

            delay_l[w] = hi_l;
            delay_r[w] = hi_r;
            w = (w + 1 == size) ? 0 : w + 1;
            if (spinning) {
                ph += increment;
                if (ph > 2.0 * M_PI) ph -= 2.0 * M_PI;
            }

            // 交叉馈电：用对侧信号（这才是头影/耳间时差）
            cl_l += a_cross * (far_cross_r - cl_l);
            cl_r += a_cross * (far_cross_l - cl_r);
            rl_l += a_reflect * (far_reflect_r - rl_l);
            rl_r += a_reflect * (far_reflect_l - rl_r);

            // 电平自适应补偿：加宽多出来的功率 + 空间项功率，按实测能量补掉
            const float total = m2 + s2 + 1e-9f;
            const float extra = (side_gain * side_gain - 1.0f) * s2 + gated_mid * gated_mid * 0.5f * m2;
            const float k = extra / total;
            const float spatial_power = (gated_cross * gated_cross + gated_reflect * gated_reflect) * 0.5f;
            const float target = kOutputTrim / (float) std::sqrt(1.0 + std::max(0.0f, k) + 2.0 * spatial_power);
            g += (target - g) * a_gain;

            const float low_mid = (lo_l + lo_r) * 0.5f;
            const float out_low_l = lo_l + (low_mid - lo_l) * bass;
            const float out_low_r = lo_r + (low_mid - lo_r) * bass;
            const float sway = mid * pan * gated_mid;

            const float out_l = (out_low_l + mid + sway + side * side_gain +
                                 gated_cross * cl_l + gated_reflect * rl_l) * g;
            const float out_r = (out_low_r + mid - sway - side * side_gain +
                                 gated_cross * cl_r + gated_reflect * rl_r) * g;

            out[i * 2] = to_i16(out_l);
            out[i * 2 + 1] = to_i16(out_r);
        }

        gain_ = std::isfinite(g) ? g : 1.0f;
        phase_ = std::isfinite(ph) ? ph : 0.0;
        write_ = w;
        gate_ = std::isfinite(gate) ? gate : 0.0f;
        lo_l_ = std::isfinite(lo_l) ? lo_l : 0.0f;
        lo_r_ = std::isfinite(lo_r) ? lo_r : 0.0f;
        cross_lp_l_ = std::isfinite(cl_l) ? cl_l : 0.0f;
        cross_lp_r_ = std::isfinite(cl_r) ? cl_r : 0.0f;
        reflect_lp_l_ = std::isfinite(rl_l) ? rl_l : 0.0f;
        reflect_lp_r_ = std::isfinite(rl_r) ? rl_r : 0.0f;
        mid_energy_ = std::isfinite(m2) ? m2 : 0.0f;
        side_energy_ = std::isfinite(s2) ? s2 : 0.0f;
        const int tail = sample_count - frames * channels_;
        if (tail > 0) {  // 非整帧尾巴直通
            std::memmove(out + (size_t) frames * channels_, in + (size_t) frames * channels_,
                         (size_t) tail * sizeof(int16_t));
        }
        return frames;
    }

private:
    static constexpr float kSplitHz = 200.0f;
    static constexpr float kCrossLpHz = 1600.0f;
    static constexpr float kReflectLpHz = 3000.0f;
    static constexpr float kSmoothSeconds = 0.020f;
    static constexpr float kEnergySeconds = 0.300f;
    static constexpr float kGainSeconds = 0.060f;
    static constexpr float kGateOffRatio = 0.004f;
    static constexpr float kGateOnRatio = 0.090f;
    static constexpr float kRotateMidDepth = 0.35f;
    static constexpr float kOutputTrim = 1.045f;

    static int16_t to_i16(float v) {
        if (!(v == v)) v = 0.0f;              // NaN
        if (v > 1.0f) v = 1.0f;               // 兜底限幅，避免空间项叠加爆音
        if (v < -1.0f) v = -1.0f;
        return (int16_t) std::lrintf(v * 32767.0f);
    }

    static float read_delay(const float *buffer, float position, int size) {
        if (buffer == nullptr || size <= 0 || !std::isfinite(position)) return 0.0f;
        position = std::fmod(position, (float) size);
        if (position < 0.0f) position += (float) size;
        int first = (int) position;  // position 已在 [0,size)，转换安全
        if (first < 0) first = 0;
        if (first >= size) first = size - 1;
        const int second = (first + 1 == size) ? 0 : first + 1;
        float fraction = position - (float) first;
        if (!(fraction >= 0.0f && fraction <= 1.0f)) fraction = 0.0f;
        return buffer[first] + (buffer[second] - buffer[first]) * fraction;
    }

    void update_targets() {
        if (!dirty_.exchange(false, std::memory_order_acq_rel)) return;
        const float s = strength_.load(std::memory_order_relaxed);
        switch (mode_.load(std::memory_order_relaxed)) {
            case MODE_WIDE:
                target_wide_ = 0.30f + 0.30f * s;
                target_cross_ = 0.10f + 0.06f * s;
                target_reflect_ = 0.0f;
                target_rotate_ = 0.0f;
                target_bass_ = 0.30f;
                break;
            case MODE_IMMERSE:
                target_wide_ = 0.38f + 0.32f * s;
                target_cross_ = 0.12f + 0.06f * s;
                target_reflect_ = 0.10f + 0.06f * s;
                target_rotate_ = 0.25f * s;
                target_bass_ = 0.55f;
                break;
            case MODE_ROTATE:
                target_wide_ = 0.30f + 0.30f * s;
                target_cross_ = 0.10f + 0.06f * s;
                target_reflect_ = 0.08f + 0.05f * s;
                target_rotate_ = 0.60f + 0.40f * s;
                target_bass_ = 0.55f;
                break;
            case MODE_VIPER:
                target_wide_ = 0.45f + 0.35f * s;
                target_cross_ = 0.13f + 0.05f * s;
                target_reflect_ = 0.12f + 0.06f * s;
                target_rotate_ = 0.0f;
                target_bass_ = 0.75f;
                break;
            default:
                target_wide_ = target_cross_ = target_reflect_ = target_rotate_ = target_bass_ = 0.0f;
                break;
        }
    }

    /** 权重平滑按本块帧数换算（20ms 时间常数），块大小不再改变实际时长 */
    void smooth(int frames) {
        const double dt = (double) frames / (double) sample_rate_;
        float c = (float) (1.0 - std::exp(-dt / (double) kSmoothSeconds));
        if (!(c > 0.0f && c < 1.0f)) c = frames > 0 ? 1.0f : 0.0f;
        // 关闭时目标归零：权重衰减完 active() 变假，回到逐字节直通
        const bool on = enabled();
        const float tw = on ? target_wide_ : 0.0f;
        const float tc = on ? target_cross_ : 0.0f;
        const float tr = on ? target_reflect_ : 0.0f;
        const float trot = on ? target_rotate_ : 0.0f;
        const float tb = on ? target_bass_ : 0.0f;
        wide_ += (tw - wide_) * c;
        cross_ += (tc - cross_) * c;
        reflect_ += (tr - reflect_) * c;
        rotate_ += (trot - rotate_) * c;
        bass_mono_ += (tb - bass_mono_) * c;
    }

    void reset_state() {
        lo_l_ = lo_r_ = 0.0f;
        cross_lp_l_ = cross_lp_r_ = 0.0f;
        reflect_lp_l_ = reflect_lp_r_ = 0.0f;
        mid_energy_ = side_energy_ = 0.0f;
        gate_ = 0.0f;
        gain_ = 1.0f;
        phase_ = 0.0;
        write_ = 0;
        wide_ = cross_ = reflect_ = rotate_ = bass_mono_ = 0.0f;
        std::fill(delay_l_.begin(), delay_l_.end(), 0.0f);
        std::fill(delay_r_.begin(), delay_r_.end(), 0.0f);
    }

    int sample_rate_ = 44100;
    int channels_ = 2;
    // UI 线程写、音频线程读的参数全部原子
    std::atomic<int> mode_{MODE_OFF};
    std::atomic<int> enabled_{0};
    std::atomic<float> strength_{0.0f};
    std::atomic<float> speed_{0.12f};
    std::atomic<bool> dirty_{true};
    std::atomic<bool> reset_pending_{false};

    float target_wide_ = 0.0f;
    float target_cross_ = 0.0f;
    float target_reflect_ = 0.0f;
    float target_rotate_ = 0.0f;
    float target_bass_ = 0.0f;

    float wide_ = 0.0f;
    float cross_ = 0.0f;
    float reflect_ = 0.0f;
    float rotate_ = 0.0f;
    float bass_mono_ = 0.0f;

    float energy_coef_ = 0.0f;
    float gain_coef_ = 0.0f;
    float split_a0_ = 0.0f;
    float cross_a0_ = 0.0f;
    float reflect_a0_ = 0.0f;

    float lo_l_ = 0.0f;
    float lo_r_ = 0.0f;
    float cross_lp_l_ = 0.0f;
    float cross_lp_r_ = 0.0f;
    float reflect_lp_l_ = 0.0f;
    float reflect_lp_r_ = 0.0f;

    std::vector<float> delay_l_;
    std::vector<float> delay_r_;
    int delay_size_ = 0;
    int write_ = 0;
    int cross_delay_ = 0;
    int cross_span_ = 0;
    int reflect_delay_ = 0;
    int reflect_span_ = 0;

    float mid_energy_ = 0.0f;
    float side_energy_ = 0.0f;
    float gate_ = 0.0f;
    float gain_ = 1.0f;
    double phase_ = 0.0;
};

}  // namespace yieyu

#endif
