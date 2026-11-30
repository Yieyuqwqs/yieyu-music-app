// 混响内核（FDN 风格：并联梳状 + 串联全通，纯 C++17，无 JNI 依赖）。
//
// 为什么先做算法混响而不是卷积：
//   · 真卷积要 IR 资产（每个房间一段脉冲响应），我们不往仓库塞二进制
//   · 程序化 IR + 分区 FFT + 重叠相加，链路长、盲写风险高
//   · 先把接口和界面固定住，将来换卷积内核时不用动上层
// 详见 PLAN.md「P2 逐项进度与拆分」。
//
// 硬约束（与 eq31 / vinyl / surround 同一套）：
//   · 关闭时逐字节直通（关掉还在残响 = bug）
//   · 反馈系数恒 < 1，任何参数下都不会自激
//   · 输出钳在 ±1 并做 NaN 兜底
//   · 参数平滑（50ms），切换房间不会咔哒

#ifndef YIEYU_REVERB_H
#define YIEYU_REVERB_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <new>
#include <vector>

namespace yieyu {

class ReverbCore {
public:
    // 房间预设：对应老项目界面的那排按钮（关/电话/教室/大厅/电影院/餐厅/卫生间/室内）
    enum Preset {
        kOff = 0,
        kPhone = 1,   // 电话：很窄、很干
        kRoom = 2,    // 教室/室内：中等
        kHall = 3,    // 大厅：长混响
        kCinema = 4,  // 电影院：更长、更暗
        kBathroom = 5,// 卫生间：短而亮、反射密
        kMax = 5,
    };

    bool configure(int sample_rate, int channels) noexcept {
        if (sample_rate < 8000 || sample_rate > 192000) return false;
        if (channels < 1 || channels > 8) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;

        // Freeverb 的经典延迟（44.1k 基准），按采样率缩放
        static const int comb_tuning[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
        static const int allpass_tuning[4] = {556, 441, 341, 225};
        const double scale = (double) sample_rate / 44100.0;

        comb_len_.clear();
        allpass_len_.clear();
        for (int i = 0; i < 8; ++i) comb_len_.push_back((int) (comb_tuning[i] * scale));
        for (int i = 0; i < 4; ++i) allpass_len_.push_back((int) (allpass_tuning[i] * scale));

        try {
            comb_l_.assign(8, std::vector<float>());
            comb_r_.assign(8, std::vector<float>());
            comb_pos_l_.assign(8, 0);
            comb_pos_r_.assign(8, 0);
            comb_store_l_.assign(8, 0.0f);
            comb_store_r_.assign(8, 0.0f);
            for (int i = 0; i < 8; ++i) {
                comb_l_[(size_t) i].assign((size_t) comb_len_[(size_t) i] + 2, 0.0f);
                // 右声道偏移质数，制造去相关（否则两个声道完全一样 = 假立体声）
                comb_r_[(size_t) i].assign((size_t) comb_len_[(size_t) i] + 23, 0.0f);
            }
            allpass_l_.assign(4, std::vector<float>());
            allpass_r_.assign(4, std::vector<float>());
            allpass_pos_l_.assign(4, 0);
            allpass_pos_r_.assign(4, 0);
            for (int i = 0; i < 4; ++i) {
                allpass_l_[(size_t) i].assign((size_t) allpass_len_[(size_t) i] + 2, 0.0f);
                allpass_r_[(size_t) i].assign((size_t) allpass_len_[(size_t) i] + 23, 0.0f);
            }
        } catch (...) {
            return false;
        }
        reset();
        return true;
    }

    void reset() noexcept {
        for (auto &v : comb_l_) std::fill(v.begin(), v.end(), 0.0f);
        for (auto &v : comb_r_) std::fill(v.begin(), v.end(), 0.0f);
        for (auto &v : allpass_l_) std::fill(v.begin(), v.end(), 0.0f);
        for (auto &v : allpass_r_) std::fill(v.begin(), v.end(), 0.0f);
        std::fill(comb_pos_l_.begin(), comb_pos_l_.end(), 0);
        std::fill(comb_pos_r_.begin(), comb_pos_r_.end(), 0);
        std::fill(allpass_pos_l_.begin(), allpass_pos_l_.end(), 0);
        std::fill(allpass_pos_r_.begin(), allpass_pos_r_.end(), 0);
        smooth_wet_ = wet_.load();
        smooth_room_ = room_.load();
        smooth_damp_ = damp_.load();
    }

    void set_preset(int preset) noexcept {
        if (preset < 0) preset = kOff;
        preset_.store(preset);
        /*
         * 13 个 IR 房间里只有前 5 个有对应的算法参数。没装 IR 时
         * （老机型 / 构建没取到资产）不能让 6..13 变成"静音的关"——
         * 那会看起来像开关坏了。统一用大厅的参数兜底，界面仍如实标"算法内核"。
         */
        const int effective = preset > kMax ? kHall : preset;
        switch (effective) {
            case kPhone:  room_.store(0.30f); damp_.store(0.70f); wet_.store(0.18f); break;
            case kRoom:   room_.store(0.55f); damp_.store(0.50f); wet_.store(0.28f); break;
            case kHall:   room_.store(0.82f); damp_.store(0.42f); wet_.store(0.38f); break;
            case kCinema: room_.store(0.88f); damp_.store(0.62f); wet_.store(0.42f); break;
            case kBathroom: room_.store(0.62f); damp_.store(0.22f); wet_.store(0.34f); break;
            default:      room_.store(0.55f); damp_.store(0.50f); wet_.store(0.0f); break;
        }
    }

    void set_wet(float wet) noexcept { wet_.store(clamp01(wet)); }
    void set_enabled(int on) noexcept { enabled_.store(on != 0 ? 1 : 0); }
    int preset() const noexcept { return preset_.load(); }

    /** @return 处理过的帧数（关闭时只做一次 memcpy） */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) noexcept {
        if (in == nullptr || out == nullptr || sample_count <= 0) return 0;
        const int frames = sample_count / channels_;
        if (enabled_.load() == 0 || preset_.load() == kOff || wet_.load() <= 0.0f) {
            std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }

        // 回写成员，否则平滑值永远停在初值（0），混响量推上去也没反应。
        // 这个坑和 surround.h 里的是同一个，仪器测试一并抓出来了。
        smooth_wet_ = smooth(smooth_wet_, wet_.load(), 0.06f);
        smooth_room_ = smooth(smooth_room_, room_.load(), 0.06f);
        smooth_damp_ = smooth(smooth_damp_, damp_.load(), 0.06f);
        const float wet = smooth_wet_;
        const float room = smooth_room_;
        const float damp = smooth_damp_;

        const float feedback = 0.7f + 0.28f * room;      // 恒 < 0.98，绝不自激
        const float damp1 = damp * 0.4f;
        const float damp2 = 1.0f - damp1;
        const float dry = 1.0f - 0.35f * wet;

        for (int f = 0; f < frames; ++f) {
            const float input_l = to_float(in[f * channels_ + 0]);
            const float input_r = channels_ > 1 ? to_float(in[f * channels_ + 1]) : input_l;
            // 两个声道都喂同一份输入，靠延迟长度的差异做去相关
            const float feed = (input_l + input_r) * 0.5f;

            float out_l = 0.0f;
            float out_r = 0.0f;
            for (int i = 0; i < 8; ++i) {
                out_l += comb(comb_l_[(size_t) i], comb_pos_l_[(size_t) i], comb_store_l_[(size_t) i],
                              feed, feedback, damp1, damp2);
                out_r += comb(comb_r_[(size_t) i], comb_pos_r_[(size_t) i], comb_store_r_[(size_t) i],
                              feed, feedback, damp1, damp2);
            }
            out_l *= 0.125f;
            out_r *= 0.125f;

            for (int i = 0; i < 4; ++i) {
                out_l = allpass(allpass_l_[(size_t) i], allpass_pos_l_[(size_t) i], out_l);
                out_r = allpass(allpass_r_[(size_t) i], allpass_pos_r_[(size_t) i], out_r);
            }

            out[f * channels_ + 0] = to_i16(input_l * dry + out_l * wet);
            if (channels_ > 1) out[f * channels_ + 1] = to_i16(input_r * dry + out_r * wet);
            for (int c = 2; c < channels_; ++c) out[f * channels_ + c] = in[f * channels_ + c];
        }
        return frames;
    }

private:
    static float clamp01(float v) noexcept { return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v); }
    static float smooth(float current, float target, float coeff) noexcept {
        return current + (target - current) * coeff;
    }
    static float to_float(int16_t v) noexcept { return (float) v / 32768.0f; }
    static int16_t to_i16(float v) noexcept {
        if (!(v == v)) v = 0.0f;
        if (v > 1.0f) v = 1.0f;
        if (v < -1.0f) v = -1.0f;
        return (int16_t) lrintf(v * 32767.0f);
    }

    /** 单个梳状滤波器：带一阶低通阻尼（衰减高频，模拟空气吸收） */
    float comb(std::vector<float> &buf, int &pos, float &store, float input,
               float feedback, float damp1, float damp2) noexcept {
        const float output = buf[(size_t) pos];
        store = output * damp2 + store * damp1;
        buf[(size_t) pos] = input + store * feedback;
        pos = (pos + 1) % (int) buf.size();
        return output;
    }

    /** 单个全通滤波器：扩散（不改变能量，只打散时间结构） */
    float allpass(std::vector<float> &buf, int &pos, float input) noexcept {
        const float bufout = buf[(size_t) pos];
        const float output = -input + bufout;
        buf[(size_t) pos] = input + bufout * 0.5f;
        pos = (pos + 1) % (int) buf.size();
        return output;
    }

    int sample_rate_ = 0;
    int channels_ = 0;
    std::vector<int> comb_len_;
    std::vector<int> allpass_len_;
    std::vector<std::vector<float>> comb_l_, comb_r_, allpass_l_, allpass_r_;
    std::vector<int> comb_pos_l_, comb_pos_r_, allpass_pos_l_, allpass_pos_r_;
    std::vector<float> comb_store_l_, comb_store_r_;
    float smooth_wet_ = 0.0f;
    float smooth_room_ = 0.55f;
    float smooth_damp_ = 0.5f;

    std::atomic<int> preset_{0};
    std::atomic<int> enabled_{0};
    std::atomic<float> wet_{0.0f};
    std::atomic<float> room_{0.55f};
    std::atomic<float> damp_{0.5f};
};

} // namespace yieyu

#endif // YIEYU_REVERB_H
