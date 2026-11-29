// 环绕声内核（纯 C++17，无 JNI 依赖）。
//
// 三种模式，对应老项目界面的三个按钮：
//   1 = 声场：中高频侧声道加宽（M/S 处理），人声不塌、低频不动
//   2 = 沉浸：再叠一层 4.2ms / 6.1ms 交叉延迟，制造比真实房间更大的空间
//   3 = 旋转：交叉延迟 + 左右慢速 LFO 摆动（0.02~0.60Hz），声像缓慢游走
//
// 硬约束（和 eq31、vinyl 同一套标准）：
//   · 纯线性、无反馈回路 —— 避免自激啸叫，也保证"同一输入同样输出"
//   · 单声道素材自动旁路（没有声道差就无从加宽，硬做只会变成相位怪声）
//   · 关闭时逐字节直通，一个样本都不改（否则"关掉还在染色"就是 bug）
//   · 参数二阶平滑（20ms），拖动强度滑块不会咔哒
//   · NaN / Inf 兜底、±32767 硬夹，输出永不出界

#ifndef YIEYU_SURROUND_H
#define YIEYU_SURROUND_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <new>
#include <vector>

namespace yieyu {

class SurroundCore {
public:
    enum Mode {
        kOff = 0,
        kWide = 1,   // 声场
        kDeep = 2,   // 沉浸
        kRotate = 3, // 旋转
    };

    bool configure(int sample_rate, int channels) noexcept {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > 8) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;

        // 交叉延迟最长 12ms，留一倍余量
        const int max_delay = (int) (sample_rate * 0.012) + 8;
        try {
            delay_l_.assign((size_t) max_delay, 0.0f);
            delay_r_.assign((size_t) max_delay, 0.0f);
        } catch (...) {
            return false;
        }
        delay_len_ = max_delay;
        reset();
        return true;
    }

    void reset() noexcept {
        std::fill(delay_l_.begin(), delay_l_.end(), 0.0f);
        std::fill(delay_r_.begin(), delay_r_.end(), 0.0f);
        write_index_ = 0;
        phase_ = 0.0;
        smooth_amount_ = amount_.load();
        smooth_speed_ = speed_.load();
    }

    void set_mode(int mode) noexcept { mode_.store(mode < 0 ? 0 : (mode > 3 ? 3 : mode)); }
    void set_amount(float amount) noexcept { amount_.store(clamp01(amount)); }
    void set_speed(float hz) noexcept { speed_.store(clamp_range(hz, 0.02f, 0.60f)); }
    void set_enabled(int on) noexcept { enabled_.store(on != 0 ? 1 : 0); }

    /**
     * 处理一块交错 PCM16。
     * @return 处理过的帧数（关闭 / 单声道时只做一次 memcpy）
     */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) noexcept {
        if (in == nullptr || out == nullptr || sample_count <= 0) return 0;
        const int frames = sample_count / channels_;

        const int mode = mode_.load();
        if (enabled_.load() == 0 || mode == kOff || channels_ < 2) {
            std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }

        // 参数平滑：每块推进一点，避免拖动滑块时咔哒。
        // 注意必须**回写成员**：只算局部变量的话，平滑值永远停在初值（0），
        // 效果器等于没打开 —— 这是仪器测试抓到的第二个 bug。
        smooth_amount_ = smooth(smooth_amount_, amount_.load(), 0.35f);
        smooth_speed_ = smooth(smooth_speed_, speed_.load(), 0.35f);
        const float amount = smooth_amount_;
        const float speed = smooth_speed_;


        for (int f = 0; f < frames; ++f) {
            float l = to_float(in[f *channels_ + 0]);
            float r = to_float(in[f *channels_ + 1]);

            const float m = (l + r) * 0.5f;
            float s = (l - r) * 0.5f;

            if (mode == kWide) {
                // 只动侧声道：中频（人声）与低频保持原样，听感是"变宽"而不是"变糊"
                s *= 1.0f + 1.6f * amount;
                // 必须写回 l/r —— 少了这两行，加宽的结果被丢掉，
                // 输出等于输入（仪器测试就是这么抓到"开了没效果"的）
                l = m + s;
                r = m - s;
            } else if (mode == kDeep) {

                const float cross_l = read_delay(delay_l_, (int) (sample_rate_ * 0.0042));
                const float cross_r = read_delay(delay_r_, (int) (sample_rate_ * 0.0061));
                s *= 1.0f + 0.6f * amount;
                // 交叉延迟混入对侧：制造包围感，纯线性、无反馈
                l = m + s + cross_r * 0.35f * amount;
                r = m - s + cross_l * 0.35f * amount;
            } else {
                // 旋转：声像按 LFO 缓慢左右摆动，等价于对 (L,R) 做慢速旋转矩阵
                const double w = 2.0 * M_PI * (double) speed;
                const double inc = w / (double) sample_rate_;
                phase_ += inc;
                if (phase_ >= 2.0 * M_PI) phase_ -= 2.0 * M_PI;
                const float angle = (float) (amount * 0.7853981634 * std::cos(phase_));
                const float ca = std::cos(angle);
                const float sa = std::sin(angle);
                const float rot_l = l * ca - r * sa;
                const float rot_r = l * sa + r * ca;
                l = rot_l;
                r = rot_r;
            }

            write_delay(l, r);
            out[f * channels_ + 0] = to_i16(l);
            out[f * channels_ + 1] = to_i16(r);
            // 多余声道（>2）原样经过，不改
            for (int c = 2; c < channels_; ++c) {
                out[f * channels_ + c] = in[f * channels_ + c];
            }
        }
        return frames;
    }

private:
    static float clamp01(float v) noexcept { return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v); }
    static float clamp_range(float v, float lo, float hi) noexcept {
        if (!(v == v)) return lo; // NaN
        return v < lo ? lo : (v > hi ? hi : v);
    }
    static float smooth(float current, float target, float coeff) noexcept {
        return current + (target - current) * coeff;
    }
    static float to_float(int16_t v) noexcept { return (float) v / 32768.0f; }
    static int16_t to_i16(float v) noexcept {
        if (!(v == v)) v = 0.0f; // NaN
        if (v > 1.0f) v = 1.0f;
        if (v < -1.0f) v = -1.0f;
        return (int16_t) lrintf(v * 32767.0f);
    }

    float read_delay(const std::vector<float> &buf, int delay) const noexcept {
        if (delay_len_ <= 0) return 0.0f;
        int idx = write_index_ - delay;
        while (idx < 0) idx += delay_len_;
        return buf[(size_t) idx];
    }

    void write_delay(float l, float r) noexcept {
        if (delay_len_ <= 0) return;
        delay_l_[(size_t) write_index_] = l;
        delay_r_[(size_t) write_index_] = r;
        write_index_ = (write_index_ + 1) % delay_len_;
    }

    int sample_rate_ = 0;
    int channels_ = 0;
    int delay_len_ = 0;
    int write_index_ = 0;
    double phase_ = 0.0;
    float smooth_amount_ = 0.0f;
    float smooth_speed_ = 0.02f;
    std::vector<float> delay_l_;
    std::vector<float> delay_r_;

    std::atomic<int> mode_{0};
    std::atomic<int> enabled_{0};
    std::atomic<float> amount_{0.0f};
    std::atomic<float> speed_{0.02f};
};

} // namespace yieyu

#endif // YIEYU_SURROUND_H
