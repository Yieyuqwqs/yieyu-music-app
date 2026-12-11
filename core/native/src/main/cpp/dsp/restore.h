// ---------------------------------------------------------------------------
// 修复内核：去削波 declipping + 降噪 denoise（纯 C++17，无 JNI 依赖）。
//
// 两件事共用一条 STFT 延迟线（一次 FFT 往返，延迟恒为 FFT 长度，
// 44.1/48k 为 2048 帧 ≈46ms），插在效果链最前面（主增益后、人声/EQ 前）：
// 源信号先修好，后面的分离/均衡/压缩才不会把削波谐波与底噪一起放大。
//
// 去削波（时域，STFT 之前对历史缓冲原地修复）：
//   削波的特征不是「声音大」，而是「峰顶被削成平台」：连续 ≥3 个同号样本
//   贴在近期峰值附近且几乎等高（平台内高低差 ≤0.01）。正常正弦峰顶在
//   同一电平带内的高低差远大于此，不会误判；即使误判，插值结果也与
//   原曲线几乎重合。检出平台后用边界值+边界斜率做三次 Hermite 插值
//   把峰顶「长」回去，峰值上限 1.45×平台（防斜率异常冲过头）。
//   强度同时控制检测门限（贴峰值的程度：1.0→89.5% 峰值，0→99.5%）
//   与修复混合比。修复峰值天然高于平台、可能超过满量程，所以去削波
//   开启时湿声整体留余量（强度 1 时约 -1.7dB），界面须如实标注；
//   这也是专业去削波器的通行做法（不留余量就只能把峰顶再削回去）。
//   边界（如实）：只修「削成平台」的硬削波；软饱和/限幅压扁的波形
//   没有平台、检不出，也不假装能修。平台长于约 35ms（1536 帧@44.1k）
//   的极端削波超出历史窗口，只能修到窗口内部分。
//
// 降噪（频域谱减，STFT 内）：
//   每 bin 维护噪声功率估计：bin 功率接近估计值时（大概率只有噪声）
//   快速跟随，远高于估计时（大概率有信号）几乎不学——避免把音乐本身
//   学成噪声。增益 g = sqrt(max(1 - α·N/P, gmin²))，α/gmin 由强度
//   决定（强度 1：α=2、最大压制约 -22dB）；增益做时间平滑 + 频率
//   3 点平滑压音乐噪声；左右声道共用一份增益（按两声道较大功率算），
//   声像不漂。50Hz 以下不动（那是隆隆声不是嘶声，动了低频会泵）。
//   边界（如实）：这是经典谱减、不是 AI 降噪——对恒定底噪（磁带嘶声、
//   老录音底噪、风扇声）有效；对与音乐同频段起伏的噪声只能压一部分，
//   强度拉满时安静段落的弱细节（混响尾巴、弱泛音）会被一并压低。
//   噪声估计需要约 1~2 秒收敛，刚开启/刚切歌时效果渐入，不是故障。
//
// 关闭语义：两项都关（或强度为 0）时输出为延迟 latencyFrames() 帧的
// 干声，逐字节一致（干声延迟线存 int16 原值）；协调者若从未启用过
// 就不调用本内核，则零延迟、零 CPU（同人声的 latch 取舍，见
// audio_engine.h）。单声道照常工作（与人声不同，修复不需要左右差）；
// 声道 >2 时只修前两声道，其余走同一延迟线保持对齐。
//
// 线程与实时性：configure 只在创建线程调用；process 单音频线程调用；
// 参数经 atomic 跨线程传递；全部缓冲预分配，热路径零分配零锁。
// ---------------------------------------------------------------------------

#ifndef YIEYU_RESTORE_H
#define YIEYU_RESTORE_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

#include "convolver.h"  // 复用 yieyu::FftRadix2（同 vocal.h 的理由）

namespace yieyu {
namespace restore {

class RestoreCore {
public:
    static constexpr int kMaxChannels = 8;

    RestoreCore() = default;
    RestoreCore(const RestoreCore &) = delete;
    RestoreCore &operator=(const RestoreCore &) = delete;

    /** 创建线程调用。采样率 8k..768k，声道 1..8；失败返回 false。 */
    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        wet_channels_ = channels < 2 ? 1 : 2;
        fft_size_ = sample_rate <= 16000 ? 1024
                    : sample_rate <= 64000 ? 2048
                    : sample_rate <= 128000 ? 4096
                                            : 8192;
        hop_ = fft_size_ / 4;
        bins_ = fft_size_ / 2 + 1;
        try {
            if (!fft_.init(fft_size_)) return false;
            window_.assign((size_t) fft_size_, 0.0f);
            for (int ch = 0; ch < 2; ++ch) {
                hist_[ch].assign((size_t) fft_size_, 0.0f);
                stage_[ch].assign((size_t) hop_, 0.0f);
                ola_[ch].assign((size_t) fft_size_, 0.0f);
                wet_queue_[ch].assign((size_t) fft_size_, 0.0f);
                spec_re_[ch].assign((size_t) fft_size_, 0.0f);
                spec_im_[ch].assign((size_t) fft_size_, 0.0f);
            }
            dry_.assign((size_t) kMaxChannels * (size_t) fft_size_, 0);
            power_smooth_.assign((size_t) bins_, 0.0f);
            noise_power_.assign((size_t) bins_, 0.0f);
            power_min_.assign((size_t) bins_, 0.0f);
            power_prefix_.assign((size_t) bins_ + 1, 0.0f);
            gain_.assign((size_t) bins_, 1.0f);
            gain_smooth_.assign((size_t) bins_, 1.0f);
        } catch (...) {
            return false;
        }
        for (int i = 0; i < fft_size_; ++i) {
            window_[(size_t) i] =
                0.5f - 0.5f * std::cos(2.0f * kPi * (float) i / (float) fft_size_);
        }
        // 低频保护权重：50Hz 以下增益恒 1，50~100Hz 对数过渡到全量降噪
        low_guard_.assign((size_t) bins_, 1.0f);
        for (int k = 0; k < bins_; ++k) {
            const float freq = (float) k * (float) sample_rate_ / (float) fft_size_;
            low_guard_[(size_t) k] = freq <= 50.0f ? 0.0f
                                     : freq >= 100.0f ? 1.0f
                                                      : std::log(freq / 50.0f) / std::log(2.0f);
        }
        alpha_wet_ = (float) (1.0 - std::exp(-1.0 / ((double) sample_rate_ * 0.030)));
        peak_decay_ = (float) std::exp(-1.0 / (double) sample_rate_);  // 峰值估计 τ=1s
        clearState();
        return true;
    }

    // ---- 参数（任意线程写，音频线程读，全部无锁）----
    /** 整组设置：强度非有限整组拒绝、保持旧值；有限值夹到 0..1 */
    bool setParams(bool declip_enabled, float declip_strength,
                   bool denoise_enabled, float denoise_strength) {
        if (!std::isfinite(declip_strength) || !std::isfinite(denoise_strength)) {
            return false;
        }
        declip_enabled_.store(declip_enabled, std::memory_order_relaxed);
        declip_strength_.store(
            std::max(0.0f, std::min(1.0f, declip_strength)),
            std::memory_order_relaxed);
        denoise_enabled_.store(denoise_enabled, std::memory_order_relaxed);
        denoise_strength_.store(
            std::max(0.0f, std::min(1.0f, denoise_strength)),
            std::memory_order_relaxed);
        return true;
    }
    bool declipEnabled() const { return declip_enabled_.load(std::memory_order_relaxed); }
    float declipStrength() const { return declip_strength_.load(std::memory_order_relaxed); }
    bool denoiseEnabled() const { return denoise_enabled_.load(std::memory_order_relaxed); }
    float denoiseStrength() const { return denoise_strength_.load(std::memory_order_relaxed); }
    /** 任一修复真在工作（开关开且强度 >0） */
    bool active() const {
        return (declipEnabled() && declipStrength() > 0.0f) ||
               (denoiseEnabled() && denoiseStrength() > 0.0f);
    }

    /** 任意线程可调：只置标志，音频线程在下一块 process 开头真正清状态 */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    /** 固定延迟帧数（恒为 FFT 长度，与开关/强度/块大小无关） */
    int latencyFrames() const { return fft_size_; }
    int channels() const { return channels_; }
    int sampleRate() const { return sample_rate_; }

    /**
     * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
     * @param sample_count 样本总数（= 帧数 × 声道数；非整帧尾巴原样透传）
     * @return 处理的帧数；参数非法返回 0（调用方回退）
     * 两项都关/强度 0 且淡出完成后，输出为延迟 latencyFrames() 帧的
     * 干声，逐字节一致。单音频线程调用，零分配零锁。
     */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0 || channels_ < 1) return 0;
        const int frames = sample_count / channels_;
        const int tail = sample_count - frames * channels_;
        if (reset_pending_.exchange(false, std::memory_order_acq_rel)) clearState();

        const bool declip_on = declipEnabled() && declipStrength() > 0.0f;
        const bool denoise_on = denoiseEnabled() && denoiseStrength() > 0.0f;
        const float wet_target = (declip_on || denoise_on) ? 1.0f : 0.0f;
        // 去削波留余量：修复峰值高于平台，湿声整体压一点防再削顶
        const float headroom_target =
            declip_on ? 1.0f - 0.18f * declipStrength() : 1.0f;

        for (int f = 0; f < frames; ++f) {
            const int16_t *src = in + (size_t) f * (size_t) channels_;
            int16_t *dst = out + (size_t) f * (size_t) channels_;
            int16_t cur[kMaxChannels];
            for (int ch = 0; ch < channels_; ++ch) cur[ch] = src[ch];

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
            headroom_ += (headroom_target - headroom_) * alpha_wet_;

            if (wet_ == 0.0f) {
                for (int ch = 0; ch < channels_; ++ch) dst[ch] = dry[ch];  // 逐字节干声
                // 湿队列仍要推进一帧保持与干声对齐（值不用，但位置不能漂）
                popWet(0);
                if (wet_channels_ > 1) popWet(1);
            } else {
                for (int ch = 0; ch < channels_; ++ch) {
                    if (ch < wet_channels_) {
                        const float wet_sample = popWet(ch) * headroom_;
                        const float dry_sample = (float) dry[ch] * (1.0f / 32768.0f);
                        dst[ch] = toI16(dry_sample + (wet_sample - dry_sample) * wet_);
                    } else {
                        dst[ch] = dry[ch];
                    }
                }
            }

            for (int ch = 0; ch < wet_channels_; ++ch) {
                const float x = (float) cur[ch] * (1.0f / 32768.0f);
                stage_[ch][(size_t) stage_pos_] = x;
                const float mag = std::fabs(x);
                float &peak = peak_est_[ch];
                peak = mag > peak ? mag : peak * peak_decay_;
            }
            if (++stage_pos_ >= hop_) {
                stage_pos_ = 0;
                processHop(declip_on, denoise_on);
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

    static int16_t toI16(float v) {
        if (!(v == v)) v = 0.0f;  // NaN 兜底
        v = std::max(-1.0f, std::min(1.0f, v));
        return (int16_t) std::lrint(v * 32767.0f);
    }

    /** 仅音频线程（或 configure 时）调用 */
    void clearState() {
        for (int ch = 0; ch < 2; ++ch) {
            std::fill(hist_[ch].begin(), hist_[ch].end(), 0.0f);
            std::fill(stage_[ch].begin(), stage_[ch].end(), 0.0f);
            std::fill(ola_[ch].begin(), ola_[ch].end(), 0.0f);
            std::fill(wet_queue_[ch].begin(), wet_queue_[ch].end(), 0.0f);
            peak_est_[ch] = 0.0f;
        }
        std::fill(dry_.begin(), dry_.end(), (int16_t) 0);
        std::fill(power_smooth_.begin(), power_smooth_.end(), 0.0f);
        std::fill(noise_power_.begin(), noise_power_.end(), 0.0f);
        std::fill(power_min_.begin(), power_min_.end(), 0.0f);
        hop_count_ = 0;
        seeded_global_power_ = -1.0f;
        reseed_countdown_ = 0;
        std::fill(gain_.begin(), gain_.end(), 1.0f);
        std::fill(gain_smooth_.begin(), gain_smooth_.end(), 1.0f);
        stage_pos_ = 0;
        dry_pos_ = 0;
        // 湿队列预填一个 hop 的零，与干声延迟线配合使总延迟恒为 fft_size_
        queue_head_ = 0;
        queue_count_ = hop_;
        wet_ = 0.0f;
        headroom_ = 1.0f;
    }

    float popWet(int ch) {
        const float v = wet_queue_[ch][(size_t) queue_head_];
        if (ch == wet_channels_ - 1) {
            queue_head_ = (queue_head_ + 1) % fft_size_;
            --queue_count_;
        }
        return v;
    }

    void pushWetHop() {
        for (int i = 0; i < hop_; ++i) {
            const int tail = (queue_head_ + queue_count_) % fft_size_;
            for (int ch = 0; ch < wet_channels_; ++ch) {
                wet_queue_[ch][(size_t) tail] = ola_[ch][(size_t) i];
            }
            ++queue_count_;
        }
    }

    /**
     * 去削波：扫描历史中「刚攒满一个 hop 前瞻」的区段，修复在此区段内
     * 结束的削波平台。平台起点可以更早（长平台），终点必须已落入区段
     * 才能看到平台后的下降斜率。修复原地写回历史，后续 STFT 帧看到的
     * 就是修好的波形；已修复处不再是平台，不会被重复修复。
     */
    void declipChannel(int ch, float strength) {
        float *hist = hist_[ch].data();
        const float peak = peak_est_[ch];
        if (peak < 0.05f) return;  // 整体太安静：没有可信的平台参照，不动
        const float threshold = peak * (0.995f - 0.10f * strength);
        const int scan_begin = fft_size_ - 2 * hop_;
        const int scan_end = fft_size_ - hop_;  // 平台须在 [scan_begin, scan_end) 内结束
        int i = 0;
        while (i < scan_end) {
            if (std::fabs(hist[i]) < threshold) {
                ++i;
                continue;
            }
            const float sign = hist[i] > 0.0f ? 1.0f : -1.0f;
            // 平台是「贴着门限以上且近乎等高」的一段：从 i 起延伸，
            // 高低差一旦超过 0.01 就断开——上升斜坡样本因此自成短段被
            // 跳过，真正的平台段随后被单独检出（不能把斜坡算进平台，
            // 否则平坦度判定永远被斜坡的高低差否决）。
            int j = i;
            float lo = std::fabs(hist[i]);
            float hi = lo;
            while (j < fft_size_ && hist[j] * sign >= threshold) {
                const float mag = std::fabs(hist[j]);
                if (std::max(hi, mag) - std::min(lo, mag) > 0.01f) break;
                lo = std::min(lo, mag);
                hi = std::max(hi, mag);
                ++j;
            }
            // 平台 = [i, j)：长度 ≥3、终点已确认（j 在扫描区内且后面
            // 有样本可取斜率）、起点前有样本可取斜率
            const bool is_plateau = j - i >= 3 &&
                                    j >= scan_begin && j < scan_end && i >= 2;
            if (is_plateau) repairPlateau(hist, i, j, sign, hi, strength);
            i = j > i ? j : i + 1;
        }
    }

    /** 三次 Hermite 把平台 [a, b) 的峰顶长回去；结果夹在 [平台高, 1.45×平台] */
    static void repairPlateau(float *hist, int a, int b, float sign,
                              float plateau, float strength) {
        const float x0 = hist[a - 1];
        const float x1 = hist[b];
        const float m0 = x0 - hist[a - 2];       // 进入平台前的斜率（每样本）
        const float m1 = hist[b + 1] - x1;       // 离开平台后的斜率
        const float span = (float) (b - a + 1);  // x0 到 x1 的样本间隔数
        const float cap = std::min(plateau * 1.45f, 1.30f);
        for (int i = a; i < b; ++i) {
            const float t = (float) (i - a + 1) / span;
            const float t2 = t * t;
            const float t3 = t2 * t;
            float v = (2.0f * t3 - 3.0f * t2 + 1.0f) * x0 +
                      (t3 - 2.0f * t2 + t) * span * m0 +
                      (-2.0f * t3 + 3.0f * t2) * x1 +
                      (t3 - t2) * span * m1;
            float mag = std::fabs(v);
            mag = std::max(mag, std::fabs(hist[i]));  // 只抬不压
            mag = std::min(mag, cap);
            const float repaired = sign * mag;
            hist[i] += (repaired - hist[i]) * strength;
        }
    }

    /** 攒满一个 hop：去削波（时域）→ STFT 谱减降噪 → OLA 出一个 hop */
    void processHop(bool declip_on, bool denoise_on) {
        const int keep = fft_size_ - hop_;
        for (int ch = 0; ch < wet_channels_; ++ch) {
            std::memmove(hist_[ch].data(), hist_[ch].data() + hop_,
                         (size_t) keep * sizeof(float));
            std::memcpy(hist_[ch].data() + keep, stage_[ch].data(),
                        (size_t) hop_ * sizeof(float));
            if (declip_on) declipChannel(ch, declipStrength());
            for (int i = 0; i < fft_size_; ++i) {
                spec_re_[ch][(size_t) i] = hist_[ch][(size_t) i] * window_[(size_t) i];
                spec_im_[ch][(size_t) i] = 0.0f;
            }
            fft_.forward(spec_re_[ch].data(), spec_im_[ch].data());
        }

        updateDenoiseGain(denoise_on);

        for (int ch = 0; ch < wet_channels_; ++ch) {
            for (int k = 0; k < bins_; ++k) {
                const float g = gain_smooth_[(size_t) k];
                spec_re_[ch][(size_t) k] *= g;
                spec_im_[ch][(size_t) k] *= g;
                if (k > 0 && k < fft_size_ / 2) {
                    spec_re_[ch][(size_t) (fft_size_ - k)] *= g;
                    spec_im_[ch][(size_t) (fft_size_ - k)] *= g;
                }
            }
            fft_.inverse(spec_re_[ch].data(), spec_im_[ch].data());
            const float ola_scale = 2.0f / 3.0f;  // Hann² 75% 重叠 COLA 归一
            for (int i = 0; i < fft_size_; ++i) {
                ola_[ch][(size_t) i] +=
                    spec_re_[ch][(size_t) i] * window_[(size_t) i] * ola_scale;
            }
        }
        pushWetHop();
        for (int ch = 0; ch < wet_channels_; ++ch) {
            std::memmove(ola_[ch].data(), ola_[ch].data() + hop_,
                         (size_t) keep * sizeof(float));
            std::fill(ola_[ch].begin() + keep, ola_[ch].end(), 0.0f);
        }
    }

    /**
     * 噪声估计 + 谱减增益（MCRA 式存在概率门控）。
     * 估计在降噪关闭时也持续更新（只要湿路在跑），用户中途打开时
     * 估计已就绪、不用等收敛；增益关闭时恒 1。
     *
     * 为什么不用「功率接近估计才更新」的朴素门控：单帧周期图方差极大，
     * 谷底能低到均值的百分之一，朴素门控只在谷底更新、估计被拖到
     * 均值的零头，谱减等于没开（主机实测踩过）。MCRA 的做法是先用
     * 「平滑功率 / 近期最小功率」判信号存在：比值大 = 有信号、不学；
     * 比值小 = 大概率只有噪声、正常跟随均值。最小功率只作比值参照，
     * 它的统计偏差不进入增益。
     */
    void updateDenoiseGain(bool denoise_on) {
        const float strength = denoiseStrength();
        const float alpha = 0.3f + 1.7f * strength;         // 谱减过减因子
        const float gmin = 1.0f - 0.92f * strength;         // 最大压制底
        ++hop_count_;
        // 播种时机：历史填满 + 平滑功率收敛后（16 hop ≈186ms@44.1k）。
        // 首帧历史是零，那时播种会把估计钉死在 0 且门控永不学习。
        // 若播种时全频近乎静音（静音前奏）而之后电平跃升，重新播种
        // 一次——否则估计停在静音值、整首降噪等于没开。
        float global_power = 0.0f;
        for (int k = 0; k < bins_; ++k) {
            float power = 0.0f;
            for (int ch = 0; ch < wet_channels_; ++ch) {
                const float re = spec_re_[ch][(size_t) k];
                const float im = spec_im_[ch][(size_t) k];
                power = std::max(power, re * re + im * im);
            }
            float &smoothed = power_smooth_[(size_t) k];
            smoothed += (power - smoothed) * 0.12f;  // τ≈8 hop 重平滑
            global_power += smoothed;
        }
        global_power /= (float) bins_;
        // 静音播种后电平跃升：先等 16 hop 让平滑功率收敛再重播种，
        // 跃升瞬间播种只会种下爬升途中的零头、之后被存在门控锁死
        if (seeded_global_power_ >= 0.0f && seeded_global_power_ < 1e-6f &&
            global_power > 1e-4f && reseed_countdown_ == 0) {
            reseed_countdown_ = 16;
        }
        const bool seed_now =
            (hop_count_ >= 16 && seeded_global_power_ < 0.0f) ||
            (reseed_countdown_ > 0 && --reseed_countdown_ == 0);
        if (seed_now) {
            for (int k = 0; k < bins_; ++k) {
                noise_power_[(size_t) k] = power_smooth_[(size_t) k] * 0.25f;
                power_min_[(size_t) k] = power_smooth_[(size_t) k] * 0.5f;
            }
            seeded_global_power_ = global_power;
        }
        // 邻域平均功率（前缀和）：谐波 bin 远高于邻域、嘶声频谱平坦，
        // 这是「播种时就存在的持续音」与噪声的判别依据——只靠时间
        // 最小值时，持续音的最小值就是它自己，永远判不出存在。
        power_prefix_[0] = 0.0f;
        for (int k = 0; k < bins_; ++k) {
            power_prefix_[(size_t) k + 1] =
                power_prefix_[(size_t) k] + power_smooth_[(size_t) k];
        }
        for (int k = 0; k < bins_; ++k) {
            const float smoothed = power_smooth_[(size_t) k];
            float &noise = noise_power_[(size_t) k];
            float &minimum = power_min_[(size_t) k];
            if (seeded_global_power_ >= 0.0f) {
                // 近期最小：跌破即跟随，之后以约 27s 翻倍的速度缓慢
                // 回升（窗口等效约半分钟；回升太快会把持续音学成噪声）
                minimum = smoothed < minimum ? smoothed : minimum * 1.0003f;
                // 邻域取左右两侧均值的较小者：谐波泄漏 bin 的一侧邻域
                // 含主 bin、均值被污染，另一侧是干净底噪，取小才判得出
                const int left_lo = std::max(0, k - 16);
                const int left_hi = std::max(left_lo, k - 3);
                const int right_lo = std::min(bins_, k + 4);
                const int right_hi = std::min(bins_, k + 17);
                const float left_mean =
                    left_hi > left_lo
                        ? (power_prefix_[(size_t) left_hi] -
                           power_prefix_[(size_t) left_lo]) /
                              (float) (left_hi - left_lo)
                        : smoothed;
                const float right_mean =
                    right_hi > right_lo
                        ? (power_prefix_[(size_t) right_hi] -
                           power_prefix_[(size_t) right_lo]) /
                              (float) (right_hi - right_lo)
                        : smoothed;
                const float neighbor = std::min(left_mean, right_mean);
                const bool present = smoothed > 6.0f * minimum + 1e-12f ||
                                     smoothed > 8.0f * neighbor + 1e-12f;
                if (!present) {
                    noise += (smoothed - noise) * 0.04f;
                } else if (neighbor < noise) {
                    // 有信号且邻域更安静：估计向邻域底噪回落，
                    // 纠正播种时把持续音算进噪声的高估
                    noise += (neighbor - noise) * 0.02f;
                }
            }
            float target = 1.0f;
            if (denoise_on && noise > 1e-12f) {
                const float ratio =
                    alpha * noise / std::max(smoothed, 1e-12f);
                target = std::sqrt(std::max(1.0f - ratio, gmin * gmin));
                // 低频保护：50Hz 以下不压，50~100Hz 部分压
                target = 1.0f + (target - 1.0f) * low_guard_[(size_t) k];
            }
            float &g = gain_[(size_t) k];
            // 压下去快、放回来慢：底噪进出不抽吸，音乐起音不被削头
            g += (target - g) * (target < g ? 0.6f : 0.25f);
        }
        // 频率 3 点平滑压音乐噪声（孤立 bin 增益抖动听感最明显）
        for (int k = 0; k < bins_; ++k) {
            const float left = gain_[(size_t) std::max(0, k - 1)];
            const float right = gain_[(size_t) std::min(bins_ - 1, k + 1)];
            gain_smooth_[(size_t) k] =
                0.25f * left + 0.5f * gain_[(size_t) k] + 0.25f * right;
        }
    }

    // ---- 配置（configure 后不变）----
    int sample_rate_ = 0;
    int channels_ = 0;
    int wet_channels_ = 0;
    int fft_size_ = 0;
    int hop_ = 0;
    int bins_ = 0;
    float alpha_wet_ = 0.0f;
    float peak_decay_ = 1.0f;
    FftRadix2 fft_;

    // ---- 跨线程参数 ----
    std::atomic<bool> declip_enabled_{false};
    std::atomic<float> declip_strength_{0.7f};
    std::atomic<bool> denoise_enabled_{false};
    std::atomic<float> denoise_strength_{0.5f};
    std::atomic<bool> reset_pending_{false};

    // ---- 音频线程独占状态（预分配，热路径零分配）----
    std::vector<float> window_, low_guard_;
    std::vector<float> hist_[2], stage_[2], ola_[2], wet_queue_[2];
    std::vector<float> spec_re_[2], spec_im_[2];
    std::vector<float> power_smooth_, noise_power_, power_min_, power_prefix_;
    std::vector<float> gain_, gain_smooth_;
    std::vector<int16_t> dry_;
    float peak_est_[2] = {0.0f, 0.0f};
    int hop_count_ = 0;
    float seeded_global_power_ = -1.0f;  // 播种时的全频平均功率（-1=未播种）
    int reseed_countdown_ = 0;           // 静音播种后电平跃升：等平滑收敛再重播种
    int stage_pos_ = 0;
    int dry_pos_ = 0;
    int queue_head_ = 0;
    int queue_count_ = 0;
    float wet_ = 0.0f;
    float headroom_ = 1.0f;
};

}  // namespace restore
}  // namespace yieyu

#endif  // YIEYU_RESTORE_H
