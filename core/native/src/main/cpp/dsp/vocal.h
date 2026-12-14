// 人声消除 / 伴奏 + 人声增强内核（纯 C++17，无 JNI 依赖）。算法：STFT 频谱软掩蔽，
// 中置（center/side）提取。

#ifndef YIEYU_VOCAL_H
#define YIEYU_VOCAL_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

#include "convolver.h"  // 复用 yieyu::FftRadix2（预计算旋转因子 + 正/逆变换）。
                        // fft_spectrum.cpp 的 FFT 在匿名命名空间内、且每蝶形
                        // 现算 cos/sin，不可复用也不适合 STFT 热路径。

namespace yieyu {
namespace vocal {

constexpr int kModeOriginal = 0;     // 原唱直通
constexpr int kModeAccompaniment = 1;  // 伴奏（压中置人声）
constexpr int kModeEnhance = 2;      // 人声增强（抬中置）

class VocalCore {
public:
    static constexpr int kMaxChannels = 8;
    static constexpr int kMaxFft = 8192;

    VocalCore() = default;
    VocalCore(const VocalCore &) = delete;
    VocalCore &operator=(const VocalCore &) = delete;

    /** 创建线程调用。采样率 8k..768k，声道 1..8；失败返回 false。 */
    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        fft_size_ = sample_rate <= 16000 ? 1024
                    : sample_rate <= 64000 ? 2048
                    : sample_rate <= 128000 ? 4096
                                            : 8192;
        hop_ = fft_size_ / 4;
        bins_ = fft_size_ / 2 + 1;
        try {
            if (!fft_.init(fft_size_)) return false;
            window_.assign((size_t) fft_size_, 0.0f);
            band_.assign((size_t) bins_, 0.0f);
            gain_.assign((size_t) bins_, 1.0f);
            hist_l_.assign((size_t) fft_size_, 0.0f);
            hist_r_.assign((size_t) fft_size_, 0.0f);
            stage_l_.assign((size_t) hop_, 0.0f);
            stage_r_.assign((size_t) hop_, 0.0f);
            c_re_.assign((size_t) fft_size_, 0.0f);
            c_im_.assign((size_t) fft_size_, 0.0f);
            s_re_.assign((size_t) fft_size_, 0.0f);
            s_im_.assign((size_t) fft_size_, 0.0f);
            ola_.assign((size_t) fft_size_, 0.0f);
            center_queue_.assign((size_t) fft_size_, 0.0f);
            dry_.assign((size_t) kMaxChannels * (size_t) fft_size_, 0);
        } catch (...) {
            return false;
        }
        // 周期 Hann：分析+合成同窗、hop=N/4 时 Σw²=1.5，合成端乘 2/3 即 COLA 精确重建
        for (int i = 0; i < fft_size_; ++i) {
            window_[(size_t) i] =
                0.5f - 0.5f * std::cos(2.0f * kPi * (float) i / (float) fft_size_);
        }
        for (int k = 0; k < bins_; ++k) {
            band_[(size_t) k] = bandWeight((float) k * (float) sample_rate_ / (float) fft_size_);
        }
        // 平滑系数：hop 时长随 FFT 缩放后恒约 11.6ms，按真实时长算不写死
        const double hop_sec = (double) hop_ / (double) sample_rate_;
        alpha_attack_ = (float) (1.0 - std::exp(-hop_sec / 0.025));
        alpha_release_ = (float) (1.0 - std::exp(-hop_sec / 0.090));
        alpha_wet_ = (float) (1.0 - std::exp(-1.0 / ((double) sample_rate_ * 0.030)));
        clearState();
        return true;
    }

    // ---- 参数（任意线程写，音频线程读，全部无锁）----
    /** mode 只接受 0/1/2，非法值拒绝并保持旧值，返回是否接受 */
    bool setMode(int mode) {
        if (mode < kModeOriginal || mode > kModeEnhance) return false;
        mode_.store(mode, std::memory_order_relaxed);
        return true;
    }
    /** strength 夹到 0..1；NaN/±Inf 拒绝并保持旧值 */
    bool setStrength(float strength) {
        if (!std::isfinite(strength)) return false;
        strength_.store(std::max(0.0f, std::min(1.0f, strength)), std::memory_order_relaxed);
        return true;
    }
    int mode() const { return mode_.load(std::memory_order_relaxed); }
    float strength() const { return strength_.load(std::memory_order_relaxed); }

    /** 任意线程可调：只置标志，音频线程在下一块 process 开头真正清状态 */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    /** 固定延迟帧数：立体声/多声道 = FFT 长度，单声道直通 = 0 */
    int latencyFrames() const { return canSeparate() ? fft_size_ : 0; }
    /** 是否具备分离条件（声道 ≥2）；单声道恒 false，process 如实直通 */
    bool canSeparate() const { return channels_ >= 2; }
    int channels() const { return channels_; }
    int sampleRate() const { return sample_rate_; }

    /** 处理一块交错 PCM16，in == out（就地）与 in != out 均可。 */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0 || channels_ < 1) return 0;
        const int frames = sample_count / channels_;
        const int tail = sample_count - frames * channels_;
        if (!canSeparate()) {  // 单声道：无左右差可分，如实直通、不引入延迟
            if (out != in) std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }
        if (reset_pending_.exchange(false, std::memory_order_acq_rel)) clearState();

        const int mode = mode_.load(std::memory_order_relaxed);
        const float strength = strength_.load(std::memory_order_relaxed);
        const float wet_target = (mode != kModeOriginal && strength > 0.0f) ? 1.0f : 0.0f;

        for (int f = 0; f < frames; ++f) {
            const int16_t *src = in + (size_t) f * (size_t) channels_;
            int16_t *dst = out + (size_t) f * (size_t) channels_;
            // 先整帧读入再写出：in == out 就地处理不踩自己的输入
            int16_t cur[kMaxChannels];
            for (int ch = 0; ch < channels_; ++ch) cur[ch] = src[ch];

            // 干声延迟线：先读后写，环长 = FFT 长度 ⇒ 延迟恒为 fft_size_ 帧
            int16_t dry[kMaxChannels];
            for (int ch = 0; ch < channels_; ++ch) {
                int16_t &slot = dry_[(size_t) ch * (size_t) fft_size_ + (size_t) dry_pos_];
                dry[ch] = slot;
                slot = cur[ch];
            }
            dry_pos_ = (dry_pos_ + 1) % fft_size_;

            wet_ += (wet_target - wet_) * alpha_wet_;
            if (wet_target == 0.0f && wet_ < 5e-4f) wet_ = 0.0f;
            if (wet_target == 1.0f && wet_ > 0.9995f) wet_ = 1.0f;

            const float masked_center = popCenter();
            if (wet_ == 0.0f) {
                for (int ch = 0; ch < channels_; ++ch) dst[ch] = dry[ch];  // 逐字节干声
            } else {
                const float dry_center =
                    ((float) dry[0] + (float) dry[1]) * (0.5f / 32768.0f);
                const float delta = (masked_center - dry_center) * wet_;
                dst[0] = toI16((float) dry[0] * (1.0f / 32768.0f) + delta);
                dst[1] = toI16((float) dry[1] * (1.0f / 32768.0f) + delta);
                for (int ch = 2; ch < channels_; ++ch) dst[ch] = dry[ch];
            }

            stage_l_[(size_t) stage_pos_] = (float) cur[0] * (1.0f / 32768.0f);
            stage_r_[(size_t) stage_pos_] = (float) cur[1] * (1.0f / 32768.0f);
            if (++stage_pos_ >= hop_) {
                stage_pos_ = 0;
                processHop(mode, strength);
            }
        }
        if (tail > 0 && out != in) {
            const size_t offset = (size_t) frames * (size_t) channels_;
            std::memmove(out + offset, in + offset, (size_t) tail * sizeof(int16_t));
        }
        return frames;
    }

private:
    static constexpr float kPi = 3.14159265358979323846f;
    static constexpr float kFloor = 0.03f;   // 伴奏模式中置残留底（约 -30dB）
    static constexpr float kBoost = 2.2f;    // 增强模式中置最大增益（约 +6.8dB）

    static float smoothstep(float lo, float hi, float x) {
        const float t = std::max(0.0f, std::min(1.0f, (x - lo) / (hi - lo)));
        return t * t * (3.0f - 2.0f * t);
    }

    /** 人声频段权重：<80Hz 与 >~9kHz 为 0，160Hz~6kHz 为 1，对数频率过渡 */
    static float bandWeight(float freq) {
        if (freq <= 0.0f) return 0.0f;
        const float lf = std::log(freq);
        const float low = smoothstep(std::log(80.0f), std::log(160.0f), lf);
        const float high = 1.0f - smoothstep(std::log(6000.0f), std::log(9000.0f), lf);
        return low * high;
    }

    static int16_t toI16(float v) {
        if (!(v == v)) v = 0.0f;  // NaN 兜底
        v = std::max(-1.0f, std::min(1.0f, v));
        return (int16_t) std::lrint(v * 32767.0f);
    }

    /** 仅音频线程（或 configure 时）调用 */
    void clearState() {
        std::fill(hist_l_.begin(), hist_l_.end(), 0.0f);
        std::fill(hist_r_.begin(), hist_r_.end(), 0.0f);
        std::fill(stage_l_.begin(), stage_l_.end(), 0.0f);
        std::fill(stage_r_.begin(), stage_r_.end(), 0.0f);
        std::fill(ola_.begin(), ola_.end(), 0.0f);
        std::fill(center_queue_.begin(), center_queue_.end(), 0.0f);
        std::fill(dry_.begin(), dry_.end(), (int16_t) 0);
        std::fill(gain_.begin(), gain_.end(), 1.0f);
        stage_pos_ = 0;
        dry_pos_ = 0;
        // 中置队列预填一个 hop 的零：与「先弹出、后喂入」的逐帧顺序配合，
        // 使总延迟与调用块大小无关，恒为 fft_size_ 帧（见文件头）。
        queue_head_ = 0;
        queue_count_ = hop_;
        wet_ = 0.0f;
    }

    float popCenter() {
        const float v = center_queue_[(size_t) queue_head_];
        queue_head_ = (queue_head_ + 1) % fft_size_;
        --queue_count_;
        return v;
    }

    void pushCenterHop(const float *hop_samples) {
        for (int i = 0; i < hop_; ++i) {
            const int tail = (queue_head_ + queue_count_) % fft_size_;
            center_queue_[(size_t) tail] = hop_samples[i];
            ++queue_count_;
        }
    }

    /** 攒满一个 hop 后跑一帧 STFT：掩蔽中置，OLA 出一个 hop 的 C' */
    void processHop(int mode, float strength) {
        const int keep = fft_size_ - hop_;
        std::memmove(hist_l_.data(), hist_l_.data() + hop_, (size_t) keep * sizeof(float));
        std::memmove(hist_r_.data(), hist_r_.data() + hop_, (size_t) keep * sizeof(float));
        std::memcpy(hist_l_.data() + keep, stage_l_.data(), (size_t) hop_ * sizeof(float));
        std::memcpy(hist_r_.data() + keep, stage_r_.data(), (size_t) hop_ * sizeof(float));

        for (int i = 0; i < fft_size_; ++i) {
            const float w = window_[(size_t) i];
            c_re_[(size_t) i] = (hist_l_[(size_t) i] + hist_r_[(size_t) i]) * 0.5f * w;
            c_im_[(size_t) i] = 0.0f;
            s_re_[(size_t) i] = (hist_l_[(size_t) i] - hist_r_[(size_t) i]) * 0.5f * w;
            s_im_[(size_t) i] = 0.0f;
        }
        fft_.forward(c_re_.data(), c_im_.data());
        fft_.forward(s_re_.data(), s_im_.data());

        // 目标增益 g = 1 + coeff · w(f) · d，三种模式只差一个系数
        const float coeff = mode == kModeAccompaniment ? -(1.0f - kFloor) * strength
                            : mode == kModeEnhance     ? (kBoost - 1.0f) * strength
                                                        : 0.0f;
        for (int k = 0; k < bins_; ++k) {
            const float pc = c_re_[(size_t) k] * c_re_[(size_t) k] +
                             c_im_[(size_t) k] * c_im_[(size_t) k];
            const float ps = s_re_[(size_t) k] * s_re_[(size_t) k] +
                             s_im_[(size_t) k] * s_im_[(size_t) k];
            const float dominance = smoothstep(0.35f, 0.95f, pc / (pc + ps + 1e-12f));
            const float target = 1.0f + coeff * band_[(size_t) k] * dominance;
            float &g = gain_[(size_t) k];
            // 处理变强走快攻击、变弱走慢释放：切换不咔哒、掩蔽不抽吸
            const float alpha =
                std::fabs(target - 1.0f) > std::fabs(g - 1.0f) ? alpha_attack_ : alpha_release_;
            g += (target - g) * alpha;
            c_re_[(size_t) k] *= g;
            c_im_[(size_t) k] *= g;
            if (k > 0 && k < fft_size_ / 2) {  // 共轭镜像 bin 同增益，保持实信号
                c_re_[(size_t) (fft_size_ - k)] *= g;
                c_im_[(size_t) (fft_size_ - k)] *= g;
            }
        }

        fft_.inverse(c_re_.data(), c_im_.data());
        const float ola_scale = 2.0f / 3.0f;  // Hann² 75% 重叠的 COLA 归一
        for (int i = 0; i < fft_size_; ++i) {
            ola_[(size_t) i] += c_re_[(size_t) i] * window_[(size_t) i] * ola_scale;
        }
        pushCenterHop(ola_.data());
        std::memmove(ola_.data(), ola_.data() + hop_, (size_t) keep * sizeof(float));
        std::fill(ola_.begin() + keep, ola_.end(), 0.0f);
    }

    // ---- 配置（configure 后不变）----
    int sample_rate_ = 0;
    int channels_ = 0;
    int fft_size_ = 0;
    int hop_ = 0;
    int bins_ = 0;
    float alpha_attack_ = 0.0f;
    float alpha_release_ = 0.0f;
    float alpha_wet_ = 0.0f;
    FftRadix2 fft_;

    // ---- 跨线程参数 ----
    std::atomic<int> mode_{kModeOriginal};
    std::atomic<float> strength_{1.0f};
    std::atomic<bool> reset_pending_{false};

    // ---- 音频线程独占状态（预分配，热路径零分配）----
    std::vector<float> window_, band_, gain_;
    std::vector<float> hist_l_, hist_r_, stage_l_, stage_r_;
    std::vector<float> c_re_, c_im_, s_re_, s_im_, ola_, center_queue_;
    std::vector<int16_t> dry_;
    int stage_pos_ = 0;
    int dry_pos_ = 0;
    int queue_head_ = 0;
    int queue_count_ = 0;
    float wet_ = 0.0f;
};

}  // namespace vocal
}  // namespace yieyu

#endif  // YIEYU_VOCAL_H
