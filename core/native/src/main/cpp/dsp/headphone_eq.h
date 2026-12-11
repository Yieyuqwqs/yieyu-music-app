// ---------------------------------------------------------------------------
// 耳机校正 EQ 内核（纯 C++17，无 JNI 依赖）。
//
// 做什么：把内置耳机型号的 AutoEq 参数 EQ（曲线表见 headphone_profiles.h，
// 来源与许可证见仓库根 NOTICE-autoeq.txt）以 10 个 RBJ biquad 级联施加到
// 信号上，校正到 AutoEq 的 Harman 目标。强度 0..1 线性缩放全部增益
// （含前置增益）：100% 是原样曲线，50% 是 dB 域一半，0% 是平坦。
//
// 结构（沿用 eq31 的纪律，不另发明一套）：
//   · 两条链路交叉淡变：换型号时新链从零状态、零增益起步，30ms 淡入，
//     旧链同时淡出——型号切换没有系数跳变，也没有状态倾倒的咔哒声；
//   · 增益在 dB 域一阶平滑（30ms），系数只在增益真的变了的那一拍
//     （32 帧粒度）重算，稳态零重算；
//   · 转置直接 II 型 biquad，denormal 冲洗，非有限值兜底，
//     输出软限幅（|x|<=0.9 线性，之上指数膝逼近 ±1）；
//   · 关闭且淡出完成、或强度归零且增益已吸附到 0：逐字节直通
//     （memcpy，一个乘法都不做），状态清零待下次启用；
//   · Fc >= 0.48*采样率的滤波器增益目标归零（低采样率下高频段
//     如实不校正，不把系数算到奈奎斯特之外去）。
//
// 线程与实时性：configure 只在创建线程调用；process 单音频线程调用；
// enabled / profile / strength / reset 经 atomic 跨线程传递，无锁；
// 全部状态是定长成员数组，process 内零分配、零锁、零系统调用。
// 延迟：0（最小相位 biquad 级联，无额外延迟线）。
// ---------------------------------------------------------------------------

#ifndef YIEYU_HEADPHONE_EQ_H
#define YIEYU_HEADPHONE_EQ_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>

#include "headphone_profiles.h"

namespace yieyu {
namespace headphone {

class HeadphoneEqCore {
public:
    static constexpr int kMaxChannels = 8;

    HeadphoneEqCore() = default;
    HeadphoneEqCore(const HeadphoneEqCore &) = delete;
    HeadphoneEqCore &operator=(const HeadphoneEqCore &) = delete;

    /** 创建线程调用。采样率 8k..768k，声道 1..8；失败返回 false。 */
    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        k_gain_ = smoothCoef(0.030);
        k_wet_ = smoothCoef(0.020);
        k_xfade_ = smoothCoef(0.030);
        cur_.profile = -1;
        nxt_.profile = -1;
        cur_.clear();
        nxt_.clear();
        wet_ = 0.0f;
        xf_ = 0.0f;
        xfading_ = false;
        return true;
    }

    // ---- 参数（任意线程写，音频线程读，全部无锁）----
    void setEnabled(bool on) { enabled_.store(on ? 1 : 0, std::memory_order_relaxed); }
    /** profile 只接受 0..kProfileCount-1，非法值拒绝并保持旧值 */
    bool setProfile(int profile) {
        if (profile < 0 || profile >= kProfileCount) return false;
        profile_.store(profile, std::memory_order_relaxed);
        return true;
    }
    /** strength 夹到 0..1；NaN/±Inf 拒绝并保持旧值 */
    bool setStrength(float strength) {
        if (!std::isfinite(strength)) return false;
        strength_.store(std::max(0.0f, std::min(1.0f, strength)),
                        std::memory_order_relaxed);
        return true;
    }
    bool enabled() const { return enabled_.load(std::memory_order_relaxed) != 0; }
    int profile() const { return profile_.load(std::memory_order_relaxed); }
    float strength() const { return strength_.load(std::memory_order_relaxed); }

    /** 任意线程可调：只置标志，音频线程在下一块 process 开头真正清状态 */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    int channels() const { return channels_; }
    int sampleRate() const { return sample_rate_; }

    /**
     * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
     * @param sample_count 样本总数（= 帧数 × 声道数；非整帧尾巴原样透传）
     * @return 处理的帧数；参数非法返回 0（调用方回退）
     * 关闭/强度 0 且过渡完成时逐字节直通。单音频线程调用，零分配零锁。
     */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0 || channels_ < 1) {
            return 0;
        }
        const int frames = sample_count / channels_;
        const int tail = sample_count - frames * channels_;
        if (reset_pending_.exchange(false, std::memory_order_acq_rel)) {
            cur_.clear();
            nxt_.clear();
            wet_ = 0.0f;
            xf_ = 0.0f;
            xfading_ = false;
        }

        const bool want_on = enabled();
        const int want_profile = profile();
        const float strength = strength_.load(std::memory_order_relaxed);

        // 换型号：有声时交叉淡变，无声时直接换（新链零增益起步，平滑爬升）
        if (want_profile != cur_.profile && !xfading_) {
            if (wet_ <= 0.0f) {
                cur_.adopt(want_profile);
            } else {
                nxt_.adopt(want_profile);
                xfading_ = true;
                xf_ = 0.0f;
            }
        }

        // 完全关闭且已淡出：逐字节直通，状态清干净待下次启用
        if (!want_on && wet_ <= 0.0f && !xfading_) {
            cur_.clear();
            nxt_.clear();
            if (out != in) std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }
        // 强度 0 且增益已全部吸附归零：同样逐字节直通（平坦不引入往返误差）
        if (want_on && strength <= 0.0f && !xfading_ && cur_.flat()) {
            cur_.clear();  // 输出已是干声，清状态不会出声；下次启用从零平滑爬升
            if (out != in) std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }

        int pos = 0;
        while (pos < frames) {
            const int n = std::min(kChunk, frames - pos);
            step(want_on, strength);
            applyChunk(in, out, pos, n);
            if (xfading_ && xf_ >= 1.0f) {
                std::swap(cur_, nxt_);
                nxt_.clear();
                nxt_.profile = -1;
                xfading_ = false;
                xf_ = 0.0f;
            }
            pos += n;
        }

        if (tail > 0 && out != in) {
            const size_t offset = (size_t) frames * (size_t) channels_;
            std::memmove(out + offset, in + offset, (size_t) tail * sizeof(int16_t));
        }
        // 淡出完成：输出已是纯干声，清状态不会出声
        if (!want_on && wet_ <= 0.0f) {
            cur_.clear();
            nxt_.clear();
            xfading_ = false;
            xf_ = 0.0f;
        }
        return frames;
    }

private:
    static constexpr int kChunk = 32;
    static constexpr double kPi = 3.14159265358979323846;

    struct Coef {
        float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f, a1 = 0.0f, a2 = 0.0f;
    };

    /** 一条型号链路：规格引用 + 平滑增益 + 每声道 biquad 状态 */
    struct Chain {
        int profile = -1;
        float gain_db[kFiltersPerProfile] = {};
        float preamp_db = 0.0f;
        Coef coef[kFiltersPerProfile];
        float s1[kMaxChannels][kFiltersPerProfile] = {};
        float s2[kMaxChannels][kFiltersPerProfile] = {};

        /** 换上新规格：增益与状态从零起步，由平滑/交叉淡变盖住起始瞬态 */
        void adopt(int new_profile) {
            profile = new_profile;
            clear();
        }
        void clear() {
            std::memset(gain_db, 0, sizeof(gain_db));
            std::memset(s1, 0, sizeof(s1));
            std::memset(s2, 0, sizeof(s2));
            preamp_db = 0.0f;
            for (auto &c : coef) c = Coef();
        }
        bool flat() const {
            if (preamp_db != 0.0f) return false;
            for (float g : gain_db) {
                if (g != 0.0f) return false;
            }
            return true;
        }
    };

    float smoothCoef(double tau) const {
        const double dt = (double) kChunk / (double) sample_rate_;
        return (float) (1.0 - std::exp(-dt / tau));
    }

    /** RBJ biquad 系数（与 AutoEq peq.py 的 biquad_coefficients 逐项一致） */
    Coef makeCoef(const FilterSpec &spec, float gain_db) const {
        const double w0 = 2.0 * kPi * (double) spec.fc_hz / (double) sample_rate_;
        const double cos_w = std::cos(w0);
        const double alpha = std::sin(w0) / (2.0 * (double) spec.q);
        const double a = std::pow(10.0, (double) gain_db / 40.0);
        double b0, b1, b2, a0, a1, a2;
        switch (spec.type) {
            case kLowShelf: {
                const double t = 2.0 * std::sqrt(a) * alpha;
                b0 = a * ((a + 1.0) - (a - 1.0) * cos_w + t);
                b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w);
                b2 = a * ((a + 1.0) - (a - 1.0) * cos_w - t);
                a0 = (a + 1.0) + (a - 1.0) * cos_w + t;
                a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cos_w);
                a2 = (a + 1.0) + (a - 1.0) * cos_w - t;
                break;
            }
            case kHighShelf: {
                const double t = 2.0 * std::sqrt(a) * alpha;
                b0 = a * ((a + 1.0) + (a - 1.0) * cos_w + t);
                b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w);
                b2 = a * ((a + 1.0) + (a - 1.0) * cos_w - t);
                a0 = (a + 1.0) - (a - 1.0) * cos_w + t;
                a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cos_w);
                a2 = (a + 1.0) - (a - 1.0) * cos_w - t;
                break;
            }
            case kPeaking:
            default: {
                b0 = 1.0 + alpha * a;
                b1 = -2.0 * cos_w;
                b2 = 1.0 - alpha * a;
                a0 = 1.0 + alpha / a;
                a1 = -2.0 * cos_w;
                a2 = 1.0 - alpha / a;
                break;
            }
        }
        const double inv = 1.0 / a0;
        return {(float) (b0 * inv), (float) (b1 * inv), (float) (b2 * inv),
                (float) (a1 * inv), (float) (a2 * inv)};
    }

    /** 一拍：增益向「规格 × 强度」平滑，变了才重算系数 */
    void stepChain(Chain &chain, float strength) {
        if (chain.profile < 0) return;
        const Profile &spec = kProfiles[chain.profile];
        const float nyquist_guard = 0.48f * (float) sample_rate_;
        for (int i = 0; i < kFiltersPerProfile; ++i) {
            const float target = spec.filters[i].fc_hz >= nyquist_guard
                                     ? 0.0f
                                     : spec.filters[i].gain_db * strength;
            float &g = chain.gain_db[i];
            if (g != target) {
                g += (target - g) * k_gain_;
                if (std::fabs(target - g) < 0.005f) g = target;
                chain.coef[i] = makeCoef(spec.filters[i], g);
            }
        }
        const float preamp_target = spec.preamp_db * strength;
        if (chain.preamp_db != preamp_target) {
            chain.preamp_db += (preamp_target - chain.preamp_db) * k_gain_;
            if (std::fabs(preamp_target - chain.preamp_db) < 0.005f) {
                chain.preamp_db = preamp_target;
            }
        }
    }

    void step(bool want_on, float strength) {
        const float wet_target = want_on ? 1.0f : 0.0f;
        wet_ += (wet_target - wet_) * k_wet_;
        if (wet_target == 1.0f && wet_ > 0.9995f) wet_ = 1.0f;
        if (wet_target == 0.0f && wet_ < 5e-4f) wet_ = 0.0f;
        stepChain(cur_, strength);
        if (xfading_) {
            stepChain(nxt_, strength);
            xf_ += (1.0f - xf_) * k_xfade_;
            if (xf_ > 0.9995f) xf_ = 1.0f;
        }
    }

    /** 一条链路处理一个声道的一拍（就地，buf 为平面 float） */
    static void processChain(Chain &chain, float *buf, int n, int ch) {
        const float preamp = std::pow(10.0f, chain.preamp_db / 20.0f);
        for (int i = 0; i < n; ++i) buf[i] *= preamp;
        for (int f = 0; f < kFiltersPerProfile; ++f) {
            // 增益归零后继续跑到状态衰减完再断开：冻结残留状态会在
            // 下次启用时被甩到输出上（eq31 同款纪律）
            if (chain.gain_db[f] == 0.0f &&
                std::fabs(chain.s1[ch][f]) < 1e-7f &&
                std::fabs(chain.s2[ch][f]) < 1e-7f) {
                chain.s1[ch][f] = 0.0f;
                chain.s2[ch][f] = 0.0f;
                continue;
            }
            const Coef c = chain.coef[f];
            float v1 = chain.s1[ch][f];
            float v2 = chain.s2[ch][f];
            for (int i = 0; i < n; ++i) {
                const float x = buf[i];
                const float y = c.b0 * x + v1;
                v1 = c.b1 * x - c.a1 * y + v2;
                v2 = c.b2 * x - c.a2 * y;
                buf[i] = y;
            }
            if (v1 < 1e-18f && v1 > -1e-18f) v1 = 0.0f;
            if (v2 < 1e-18f && v2 > -1e-18f) v2 = 0.0f;
            if (!std::isfinite(v1)) v1 = 0.0f;
            if (!std::isfinite(v2)) v2 = 0.0f;
            chain.s1[ch][f] = v1;
            chain.s2[ch][f] = v2;
        }
    }

    static float softLimit(float x) {
        if (!std::isfinite(x)) return 0.0f;
        const float ax = std::fabs(x);
        if (ax <= 0.9f) return x;
        const float y = 1.0f - 0.1f * std::exp(-(ax - 0.9f) * 10.0f);
        return x < 0.0f ? -y : y;
    }

    void applyChunk(const int16_t *in, int16_t *out, int pos, int n) {
        for (int ch = 0; ch < channels_; ++ch) {
            float buf[kChunk];
            float buf_next[kChunk];
            for (int i = 0; i < n; ++i) {
                buf[i] = (float) in[(size_t) (pos + i) * (size_t) channels_ + ch] *
                         (1.0f / 32768.0f);
            }
            // 干声留一份：wet 混合与交叉淡变都要用未处理值
            float dry[kChunk];
            std::memcpy(dry, buf, (size_t) n * sizeof(float));
            processChain(cur_, buf, n, ch);
            if (xfading_) {
                std::memcpy(buf_next, dry, (size_t) n * sizeof(float));
                processChain(nxt_, buf_next, n, ch);
                for (int i = 0; i < n; ++i) buf[i] += (buf_next[i] - buf[i]) * xf_;
            }
            for (int i = 0; i < n; ++i) {
                const float mixed = dry[i] + (buf[i] - dry[i]) * wet_;
                const float y = softLimit(mixed);
                out[(size_t) (pos + i) * (size_t) channels_ + ch] =
                    (int16_t) std::lrint(std::max(-1.0f, std::min(1.0f, y)) * 32767.0f);
            }
        }
    }

    // ---- 配置（configure 后不变）----
    int sample_rate_ = 0;
    int channels_ = 0;
    float k_gain_ = 0.0f;
    float k_wet_ = 0.0f;
    float k_xfade_ = 0.0f;

    // ---- 跨线程参数 ----
    std::atomic<int> enabled_{0};
    std::atomic<int> profile_{0};
    std::atomic<float> strength_{1.0f};
    std::atomic<bool> reset_pending_{false};

    // ---- 音频线程独占状态（定长成员，热路径零分配）----
    Chain cur_;
    Chain nxt_;
    float wet_ = 0.0f;
    float xf_ = 0.0f;
    bool xfading_ = false;
};

}  // namespace headphone
}  // namespace yieyu

#endif  // YIEYU_HEADPHONE_EQ_H
