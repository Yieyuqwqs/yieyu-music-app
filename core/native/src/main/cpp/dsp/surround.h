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
#include <cmath>
#include <cstdint>

#include <cstring>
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
        channels_ = channels;
        sample_rate_ = sample_rate;

        delay_size_ = std::max<int>(512, (int) std::lround(sample_rate * 0.024));
        delay_l_.assign((size_t) delay_size_, 0.0f);
        delay_r_.assign((size_t) delay_size_, 0.0f);
        write_ = 0;
        cross_delay_ = std::lround(0.0006f * (float) sample_rate);
        cross_span_ = std::lround(0.0003f * (float) sample_rate);
        reflect_delay_ = std::lround(0.0024f * (float) sample_rate);
        reflect_span_ = std::lround(0.0006f * (float) sample_rate);
        split_a0_ = (float) (1.0 - std::exp(-2.0 * M_PI * kSplitHz / sample_rate));
        cross_a0_ = (float) (1.0 - std::exp(-2.0 * M_PI * kCrossLpHz / sample_rate));
        reflect_a0_ = (float) (1.0 - std::exp(-2.0 * M_PI * kReflectLpHz / sample_rate));
        smooth_coef_ = (float) (1.0 - std::exp(-128.0 / (kSmoothSeconds * sample_rate)));
        energy_coef_ = (float) (1.0 - std::exp(-1.0 / (kEnergySeconds * sample_rate)));
        gain_coef_ = (float) (1.0 - std::exp(-1.0 / (kGainSeconds * sample_rate)));
        dirty_ = true;
        reset();
        return true;
    }

    void set_mode(int mode) {
        int next = (mode >= MODE_OFF && mode <= MODE_VIPER) ? mode : MODE_OFF;
        if (next == mode_) return;
        mode_ = next;
        dirty_ = true;
    }

    void set_amount(float amount) {
        float next = amount < 0.0f ? 0.0f : (amount > 1.0f ? 1.0f : amount);
        if (std::fabs(next - strength_) < 1e-4f) return;
        strength_ = next;
        dirty_ = true;
    }

    void set_speed(float hz) {
        float next = hz < 0.02f ? 0.02f : (hz > 0.6f ? 0.6f : hz);
        if (std::fabs(next - speed_) < 1e-4f) return;
        speed_ = next;
    }

    /** 关 = 逐字节直通；但权重还在衰减时要继续处理一小会儿，否则会留下"半个效果" */
    void set_enabled(int on) { enabled_ = on != 0 ? 1 : 0; }
    bool enabled() const { return enabled_ != 0; }

    void reset() {
        lo_l_ = lo_r_ = 0.0f;
        cross_lp_l_ = cross_lp_r_ = 0.0f;
        reflect_lp_l_ = reflect_lp_r_ = 0.0f;
        mid_energy_ = side_energy_ = 0.0f;
        gate_ = 0.0f;
        gain_ = 1.0f;
        phase_ = 0.0;
        write_ = 0;
        wide_ = cross_ = reflect_ = rotate_ = bass_mono_ = 0.0f;
        for (size_t i = 0; i < delay_l_.size(); ++i) delay_l_[i] = 0.0f;
        for (size_t i = 0; i < delay_r_.size(); ++i) delay_r_[i] = 0.0f;
    }

    /** 关掉之后权重还没衰减完，也要继续输出（避免半途而废的尾巴） */
    bool active() const {
        return enabled_ != 0 || wide_ > 1e-4f || cross_ > 1e-4f || reflect_ > 1e-4f ||
               rotate_ > 1e-4f || bass_mono_ > 1e-4f;
    }

    /** 交错 PCM16 原地处理；非立体声或完全关闭时逐字节直通 */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0) return 0;
        const int frames = sample_count / channels_;
        if (channels_ != 2 || delay_size_ <= 0 || !active()) {
            std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }

        update_targets();
        smooth();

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
        const double increment = 2.0 * M_PI * speed_ / (double) sample_rate_;
        const float gate_scale = gate_;
        const float gated_cross = cross_ * gate_scale;
        const float gated_reflect = reflect_ * gate_scale;
        const float gated_mid = mid_depth * gate_scale;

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

        lo_l_ = lo_l;
        lo_r_ = lo_r;
        cross_lp_l_ = cl_l;
        cross_lp_r_ = cl_r;
        reflect_lp_l_ = rl_l;
        reflect_lp_r_ = rl_r;
        mid_energy_ = m2;
        side_energy_ = s2;
        gain_ = g;
        phase_ = ph;
        write_ = w;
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
        int first = (int) position;
        if (first >= size) first -= size;
        const int second = (first + 1 == size) ? 0 : first + 1;
        const float fraction = position - (float) first;
        return buffer[first] + (buffer[second] - buffer[first]) * fraction;
    }

    void update_targets() {
        if (!dirty_) return;
        dirty_ = false;
        const float s = strength_;
        switch (mode_) {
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

    void smooth() {
        float c = smooth_coef_;
        if (c <= 0.0f || c >= 1.0f) c = 0.125f;
        wide_ += (target_wide_ - wide_) * c;
        cross_ += (target_cross_ - cross_) * c;
        reflect_ += (target_reflect_ - reflect_) * c;
        rotate_ += (target_rotate_ - rotate_) * c;
        bass_mono_ += (target_bass_ - bass_mono_) * c;

        // 门控：side/mid 能量比太低（单声道素材）就关掉空间项，避免梳状染色
        const float total = mid_energy_ + side_energy_ + 1e-9f;
        const float ratio = side_energy_ / total;
        float target;
        if (ratio <= kGateOffRatio) {
            target = 0.0f;
        } else if (ratio >= kGateOnRatio) {
            target = 1.0f;
        } else {
            target = (ratio - kGateOffRatio) / (kGateOnRatio - kGateOffRatio);
        }
        gate_ += (target - gate_) * 0.15f;
    }

    int sample_rate_ = 44100;
    int channels_ = 2;
    int mode_ = MODE_OFF;
    int enabled_ = 0;
    float strength_ = 0.0f;
    float speed_ = 0.12f;
    bool dirty_ = true;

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

    float smooth_coef_ = 0.125f;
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
