// ---------------------------------------------------------------------------
// 高质量变调 / 变速内核：相位声码器（phase vocoder）+ 重采样（纯 C++17）。
//
// 与 Media3 Sonic 的取舍（为什么值得自研一条）：
//   Sonic 是时域 WSOLA 类算法，低延迟但音乐上易有颤音/金属感、
//   变调幅度大时谐波结构被打散。本内核是频域相位声码器：
//   STFT（Hann 窗、75% 重叠，复用 convolver.h 的 FftRadix2）做
//   时间尺度变换（保调变速），再重采样搬移音高——
//   乐器音色与谐波关系保持得明显更好，代价是固定延迟约一个 FFT 窗
//   （44.1/48k 为 4096 帧 ≈ 93/85ms）与瞬态（鼓点）轻微涂抹。
//   UI 把它做成「高质量」开关与 Sonic 二选一，入口仍只有一套倍速/变调。
//
// 参数合成（一个公式管住变速+变调）：
//   目标：输出时长 = 输入 / speed，音高 × pitchRatio。
//   声码器先做保调时间拉伸 R 倍，再按 pitchRatio 重采样
//   （音高 ×pitchRatio、时长 ÷pitchRatio），净时长 R/pitchRatio = 1/speed
//   ⇒ R = pitchRatio / speed。合成帧 hop 固定，分析指针每帧前进 hop/R。
//   真实频率由相邻分析帧相位差估计（分数分析指针版 Laroche/Dolson），
//   合成相位按真实频率推进；再做 identity phase locking
//   （Laroche & Dolson 1999）：谱峰 bin 独立推进相位，非峰 bin 的相位
//   锁定到最近谱峰的相对相位，抑制相位声码器典型的「相位感/空洞感」。
//
// 流式契约（push/pull，与 Sonic 的变长进出同构）：
//   · push_i16 吃交错 PCM16，返回实际消费帧数（环满时部分消费，
//     调用方 pull 排空后再喂，绝不覆盖未分析样本）；
//   · pull_i16 吐交错 PCM16，返回产出帧数；合成在 pull 里推进；
//   · finish() 后继续 pull 排空尾巴，总产出帧数收敛到
//     round(Σ 每块输入帧数 / 当时 speed)（变速中途改速也按段累计，
//     时长语义不乱）；ended() 为真后 pull 恒返回 0；
//   · reset() 只置标志（seek/切歌），音频线程下一次 push/pull 真清，
//     延迟线/相位/OLA 全部丢弃，上一首的尾巴串不到下一首；
//   · speed=1 且 pitchRatio=1（±0.001 内吸附）时走 FIFO 逐字节直通、
//     零延迟；中性↔非中性切换自动清状态（处理器层此时本就 inactive，
//     这里保证内核单独用也不串音）。
//
// 进度/歌词时钟语义（与 Sonic 完全一致，不发明新规则）：
//   本内核只改变「媒体时长 ↔ 播放时长」的比例，比例就是 speed；
//   处理器链 getMediaDuration(playout) = playout × speed 与 Sonic 同式，
//   ExoPlayer 的 position 始终是媒体时间，歌词时钟不用改。
//   唯一新增量是约 93ms 的固定听感延迟（声音比进度晚），与人声模块
//   46ms 同理不做时钟补偿，UI 如实标注。
//
// 线程与实时性：configure 在创建线程；push/pull 单音频线程；
//   speed/pitch/reset/finish 经 atomic 跨线程传递；全部缓冲 configure
//   时预分配，热路径零分配、零锁。声道独立处理（合成时序一致），
//   极端左右分离素材的声像可能轻微漂移——如实标注，不假装锁相立体声。
// ---------------------------------------------------------------------------

#ifndef YIEYU_VOCODER_H
#define YIEYU_VOCODER_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

#include "convolver.h"  // yieyu::FftRadix2（与 vocal.h 同一复用方式）

namespace yieyu {
namespace vocoder {

class VocoderCore {
public:
    static constexpr int kMaxChannels = 8;
    static constexpr float kMinSpeed = 0.5f;
    static constexpr float kMaxSpeed = 2.0f;
    // ±6 半音
    static constexpr float kMinPitch = 0.70710678f;
    static constexpr float kMaxPitch = 1.41421356f;

    VocoderCore() = default;
    VocoderCore(const VocoderCore &) = delete;
    VocoderCore &operator=(const VocoderCore &) = delete;

    /** 创建线程调用。采样率 8k..768k，声道 1..8；失败返回 false。 */
    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        // 窗长随采样率缩放保持约 85~93ms：变调质量靠窗长，延迟也由它定
        fft_size_ = sample_rate <= 16000 ? 1024
                    : sample_rate <= 32000 ? 2048
                    : sample_rate <= 64000 ? 4096
                    : 8192;
        hop_ = fft_size_ / 4;
        bins_ = fft_size_ / 2 + 1;
        ring_cap_ = 32768;  // 帧；push/pull 背压保证不覆盖（见 push/pull）
        try {
            if (!fft_.init(fft_size_)) return false;
            window_.assign((size_t) fft_size_, 0.0f);
            in_ring_.assign((size_t) channels_ * ring_cap_, 0.0f);
            ola_ring_.assign((size_t) channels_ * ring_cap_, 0.0f);
            bypass_ring_.assign((size_t) channels_ * ring_cap_, 0);
            prev_phase_.assign((size_t) channels_ * bins_, 0.0f);
            synth_phase_.assign((size_t) channels_ * bins_, 0.0f);
            re_.assign((size_t) fft_size_, 0.0f);
            im_.assign((size_t) fft_size_, 0.0f);
            mag_.assign((size_t) bins_, 0.0f);
            peak_of_bin_.assign((size_t) bins_, 0);
            peaks_.assign((size_t) bins_, 0);
        } catch (...) {
            return false;
        }
        for (int i = 0; i < fft_size_; ++i) {
            window_[(size_t) i] =
                0.5f - 0.5f * std::cos(2.0f * kPi * (float) i / (float) fft_size_);
        }
        clearState();
        return true;
    }

    // ---- 参数（任意线程写，音频线程读，全部无锁）----
    /**
     * speed 0.5..2.0、pitchRatio 2^(-6/12)..2^(+6/12)，有限值钳制、
     * 非有限整组拒绝保持旧值。两者都距 1 不足 0.001 时吸附为 1（直通）。
     * @return 是否接受
     */
    bool setSpeedPitch(float speed, float pitch_ratio) {
        if (!std::isfinite(speed) || !std::isfinite(pitch_ratio)) return false;
        speed = clamp(speed, kMinSpeed, kMaxSpeed);
        pitch_ratio = clamp(pitch_ratio, kMinPitch, kMaxPitch);
        if (std::fabs(speed - 1.0f) < 0.001f &&
            std::fabs(pitch_ratio - 1.0f) < 0.001f) {
            speed = 1.0f;
            pitch_ratio = 1.0f;
        }
        speed_.store(speed, std::memory_order_relaxed);
        pitch_.store(pitch_ratio, std::memory_order_relaxed);
        return true;
    }
    float speed() const { return speed_.load(std::memory_order_relaxed); }
    float pitchRatio() const { return pitch_.load(std::memory_order_relaxed); }
    /** 中性参数（直通）：处理器层据此决定 isActive */
    bool isNeutral() const {
        return speed() == 1.0f && pitchRatio() == 1.0f;
    }

    /** 任意线程可调：只置标志，音频线程下一次 push/pull 真清（seek/切歌） */
    void reset() { reset_pending_.store(true, std::memory_order_release); }
    /** 输入结束：之后 pull 排空尾巴至目标总帧数，ended() 随后为真 */
    void finish() { finishing_.store(true, std::memory_order_release); }
    bool ended() const {
        return finishing_.load(std::memory_order_acquire) &&
               produced_total_.load(std::memory_order_acquire) >=
               target_total_.load(std::memory_order_acquire) &&
               target_total_.load(std::memory_order_acquire) >= 0;
    }

    /** 固定延迟（输入帧）：一个 FFT 窗；直通时为 0 */
    int latencyFrames() const { return isNeutral() ? 0 : fft_size_; }
    int channels() const { return channels_; }
    int sampleRate() const { return sample_rate_; }
    int fftSize() const { return fft_size_; }

    /**
     * 喂入交错 PCM16，返回消费帧数（环满部分消费，pull 后再喂剩余）。
     * 单音频线程，零分配。finish 后再 push 返回 0。
     */
    int push_i16(const int16_t *in, int frames) {
        if (in == nullptr || frames <= 0 || channels_ < 1) return 0;
        applyPendingReset();
        if (finishing_.load(std::memory_order_acquire)) return 0;
        if (isNeutral()) {
            const int space = ring_cap_ - bypass_count_;
            const int take = std::min(frames, space);
            for (int f = 0; f < take; ++f) {
                const int slot = (bypass_head_ + bypass_count_ + f) % ring_cap_;
                for (int ch = 0; ch < channels_; ++ch) {
                    bypass_ring_[(size_t) ch * ring_cap_ + slot] =
                        in[(size_t) f * channels_ + ch];
                }
            }
            bypass_count_ += take;
            expected_output_ += (double) take;  // speed=1
            return take;
        }
        // 背压：未分析输入（total_in - ana_pos）不得逼近环容量
        const long long unanalyzed =
            total_in_ - (long long) std::floor(ana_pos_);
        const long long space =
            (long long) ring_cap_ - fft_size_ - std::max(0LL, unanalyzed);
        if (space <= 0) return 0;
        const int take = (int) std::min((long long) frames, space);
        for (int f = 0; f < take; ++f) {
            const int slot = (int) ((total_in_ + f) % ring_cap_);
            for (int ch = 0; ch < channels_; ++ch) {
                in_ring_[(size_t) ch * ring_cap_ + slot] =
                    (float) in[(size_t) f * channels_ + ch] * (1.0f / 32768.0f);
            }
        }
        total_in_ += take;
        expected_output_ += (double) take / (double) speed();
        return take;
    }

    /**
     * 取出交错 PCM16，返回产出帧数。合成在此推进。
     * finish 后排空至目标总帧数（不足补零、超出截断，时长精确）。
     */
    int pull_i16(int16_t *out, int max_frames) {
        if (out == nullptr || max_frames <= 0 || channels_ < 1) return 0;
        applyPendingReset();
        const bool finishing = finishing_.load(std::memory_order_acquire);
        if (finishing && target_total_.load(std::memory_order_relaxed) < 0) {
            target_total_.store((long long) std::llround(expected_output_),
                                std::memory_order_release);
        }
        if (isNeutral()) {
            int take = std::min(max_frames, bypass_count_);
            if (finishing) {
                take = (int) std::min((long long) take,
                                      std::max(0LL, target_total_.load(std::memory_order_relaxed) -
                                      produced_total_.load(std::memory_order_relaxed)));
            }
            for (int f = 0; f < take; ++f) {
                const int slot = (bypass_head_ + f) % ring_cap_;
                for (int ch = 0; ch < channels_; ++ch) {
                    out[(size_t) f * channels_ + ch] =
                        bypass_ring_[(size_t) ch * ring_cap_ + slot];
                }
            }
            bypass_head_ = (bypass_head_ + take) % ring_cap_;
            bypass_count_ -= take;
            produced_total_.fetch_add(take, std::memory_order_relaxed);
            return take;
        }

        synthesize(finishing);
        const float pitch = pitchRatio();
        int produced = 0;
        while (produced < max_frames) {
            if (finishing && produced_total_.load(std::memory_order_relaxed) +
                                     produced >=
                                 target_total_.load(std::memory_order_relaxed)) break;
            // 重采样需要拉伸流 [floor-1, floor+2] 已定稿（< syn_next_start_）
            const long long base = (long long) std::floor(resample_pos_);
            if (base + 2 >= syn_next_start_) {
                if (!finishing) break;
                // 定稿流已尽但目标未满：补零收尾（差额至多几个帧）
                for (int ch = 0; ch < channels_; ++ch) {
                    out[(size_t) produced * channels_ + ch] = 0;
                }
                ++produced;
                resample_pos_ += pitch;
                continue;
            }
            const float frac = (float) (resample_pos_ - (double) base);
            for (int ch = 0; ch < channels_; ++ch) {
                const float y0 = olaSample(ch, base - 1);
                const float y1 = olaSample(ch, base);
                const float y2 = olaSample(ch, base + 1);
                const float y3 = olaSample(ch, base + 2);
                out[(size_t) produced * channels_ + ch] =
                    toI16(catmullRom(y0, y1, y2, y3, frac));
            }
            ++produced;
            resample_pos_ += pitch;
        }
        produced_total_.fetch_add(produced, std::memory_order_relaxed);
        return produced;
    }

    /** 当前可立即 pull 的帧数估计（调用方据此备输出缓冲；不推进状态） */
    int availableFrames() const {
        if (isNeutral()) return bypass_count_;
        const double stretched_ready =
            (double) syn_next_start_ - 2.0 - resample_pos_;
        if (stretched_ready <= 0) return 0;
        return (int) (stretched_ready / (double) pitchRatio());
    }

private:
    static constexpr float kPi = 3.14159265358979323846f;

    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
    static int16_t toI16(float v) {
        if (!(v == v)) v = 0.0f;
        v = clamp(v, -1.0f, 1.0f);
        return (int16_t) std::lrint(v * 32767.0f);
    }
    /** Catmull-Rom 三次插值（重采样搬音高用，频响足够平坦） */
    static float catmullRom(float y0, float y1, float y2, float y3, float t) {
        const float t2 = t * t;
        const float t3 = t2 * t;
        return 0.5f * ((2.0f * y1) + (-y0 + y2) * t +
                       (2.0f * y0 - 5.0f * y1 + 4.0f * y2 - y3) * t2 +
                       (-y0 + 3.0f * y1 - 3.0f * y2 + y3) * t3);
    }

    void applyPendingReset() {
        const bool neutral = isNeutral();
        if (reset_pending_.exchange(false, std::memory_order_acq_rel) ||
            neutral != was_neutral_) {
            clearState();
            was_neutral_ = neutral;
        }
    }

    /** 仅音频线程（或 configure 时）调用 */
    void clearState() {
        std::fill(in_ring_.begin(), in_ring_.end(), 0.0f);
        std::fill(ola_ring_.begin(), ola_ring_.end(), 0.0f);
        std::fill(prev_phase_.begin(), prev_phase_.end(), 0.0f);
        std::fill(synth_phase_.begin(), synth_phase_.end(), 0.0f);
        total_in_ = 0;
        // 合成从负时间起步：t=0 处 OLA 已有完整四帧重叠（COLA 平坦），
        // 不会出现开头一个窗长的淡入；分析指针同比例负偏移，窗外补零。
        syn_next_start_ = -(fft_size_ - hop_);
        const double r = (double) pitchRatio() / (double) speed();
        ana_pos_ = (double) syn_next_start_ / r;
        prev_ana_pos_ = ana_pos_;
        have_prev_phase_ = false;
        ola_zeroed_up_to_ = syn_next_start_;
        resample_pos_ = 0.0;
        expected_output_ = 0.0;
        produced_total_.store(0, std::memory_order_relaxed);
        target_total_.store(-1, std::memory_order_relaxed);
        bypass_head_ = 0;
        bypass_count_ = 0;
        finishing_.store(false, std::memory_order_release);
        was_neutral_ = isNeutral();
    }

    float inSample(int ch, long long pos) const {
        if (pos < 0 || pos >= total_in_) return 0.0f;
        return in_ring_[(size_t) ch * ring_cap_ + (size_t) (pos % ring_cap_)];
    }
    float olaSample(int ch, long long pos) const {
        // OLA 环按 (pos + fft) 索引，容纳负时间起步段
        const long long shifted = pos + fft_size_;
        return ola_ring_[(size_t) ch * ring_cap_ +
                         (size_t) (shifted % ring_cap_)];
    }

    /**
     * 推进合成帧，直到分析窗没攒满（非 finish）或尾巴排完（finish）。
     * 每帧：分析 FFT → 真实频率 → 合成相位（谱峰锁定）→ IFFT → OLA。
     */
    void synthesize(bool finishing) {
        const double r = (double) pitchRatio() / (double) speed();
        const double ana_advance = (double) hop_ / r;
        while (true) {
            const long long ana_start = (long long) std::llround(ana_pos_);
            if (finishing) {
                // 分析窗起点越过最后一个输入样本后，尾巴已全部进入 OLA
                if (ana_start >= total_in_) break;
            } else if (ana_start + fft_size_ > total_in_) {
                break;  // 窗还没攒满，等更多输入
            }
            // OLA 背压：未被重采样消费的定稿不得逼近环容量
            const long long ola_backlog =
                (syn_next_start_ + fft_size_) -
                (long long) std::floor(resample_pos_);
            if (ola_backlog > (long long) ring_cap_ - fft_size_) break;

            // 新进入 OLA 的槽位先清零（环复用，旧圈残值不能叠进来）
            const long long zero_from =
                std::max(ola_zeroed_up_to_, syn_next_start_);
            for (long long t = zero_from; t < syn_next_start_ + fft_size_; ++t) {
                const size_t slot =
                    (size_t) ((t + fft_size_) % ring_cap_);
                for (int ch = 0; ch < channels_; ++ch) {
                    ola_ring_[(size_t) ch * ring_cap_ + slot] = 0.0f;
                }
            }
            ola_zeroed_up_to_ = syn_next_start_ + fft_size_;

            const double actual_advance = ana_pos_ - prev_ana_pos_;
            for (int ch = 0; ch < channels_; ++ch) {
                processChannelFrame(ch, ana_start, actual_advance);
            }
            prev_ana_pos_ = ana_pos_;
            ana_pos_ += ana_advance;
            syn_next_start_ += hop_;
        }
    }

    void processChannelFrame(int ch, long long ana_start,
                             double ana_advance) {
        for (int i = 0; i < fft_size_; ++i) {
            re_[(size_t) i] =
                inSample(ch, ana_start + i) * window_[(size_t) i];
            im_[(size_t) i] = 0.0f;
        }
        fft_.forward(re_.data(), im_.data());

        float *prev_phase = &prev_phase_[(size_t) ch * bins_];
        float *synth_phase = &synth_phase_[(size_t) ch * bins_];
        for (int k = 0; k < bins_; ++k) {
            mag_[(size_t) k] = std::hypot(re_[(size_t) k], im_[(size_t) k]);
        }
        // 分析相位借存 re_[0..bins_)：幅度已提取到 mag_，re_ 原值不再需要，
        // 省一块 bins_ 大小的 scratch（合成谱随后覆盖同一区域）
        for (int k = 0; k < bins_; ++k) {
            re_[(size_t) k] = std::atan2(im_[(size_t) k], re_[(size_t) k]);
        }
        const float *ana_phase = re_.data();

        if (!have_prev_phase_ || ana_advance <= 0.0) {
            for (int k = 0; k < bins_; ++k) synth_phase[k] = ana_phase[k];
        } else {
            advanceSynthPhase(ana_phase, prev_phase, synth_phase,
                              ana_advance);
        }
        for (int k = 0; k < bins_; ++k) prev_phase[k] = ana_phase[k];
        if (ch == channels_ - 1) have_prev_phase_ = true;

        // 合成谱：幅度取当前分析帧，相位取推进后的合成相位
        for (int k = 0; k < bins_; ++k) {
            const float mag = mag_[(size_t) k];
            const float phase = synth_phase[k];
            re_[(size_t) k] = mag * std::cos(phase);
            im_[(size_t) k] = mag * std::sin(phase);
        }
        im_[0] = 0.0f;
        im_[(size_t) (fft_size_ / 2)] = 0.0f;
        for (int k = 1; k < fft_size_ / 2; ++k) {
            re_[(size_t) (fft_size_ - k)] = re_[(size_t) k];
            im_[(size_t) (fft_size_ - k)] = -im_[(size_t) k];
        }
        fft_.inverse(re_.data(), im_.data());

        const float ola_scale = 2.0f / 3.0f;  // Hann² 75% 重叠 COLA 归一
        for (int i = 0; i < fft_size_; ++i) {
            const long long t = syn_next_start_ + i;
            const size_t slot = (size_t) ((t + fft_size_) % ring_cap_);
            ola_ring_[(size_t) ch * ring_cap_ + slot] +=
                re_[(size_t) i] * window_[(size_t) i] * ola_scale;
        }
    }

    /**
     * 合成相位推进 + identity phase locking。
     * 谱峰 bin：按真实频率独立推进；非峰 bin：锁定到最近谱峰，
     * 保持与谱峰的分析相对相位（垂直相位相干）。
     */
    void advanceSynthPhase(const float *ana_phase, const float *prev_phase,
                           float *synth_phase, double ana_advance) {
        // 找谱峰（幅度局部极大），并给每个 bin 指派最近谱峰
        int peak_count = 0;
        for (int k = 0; k < bins_; ++k) {
            const float left = k > 0 ? mag_[(size_t) k - 1] : -1.0f;
            const float right =
                k + 1 < bins_ ? mag_[(size_t) k + 1] : -1.0f;
            if (mag_[(size_t) k] > left && mag_[(size_t) k] >= right) {
                peaks_[(size_t) peak_count++] = k;
            }
        }
        if (peak_count == 0) peaks_[(size_t) peak_count++] = 0;
        int peak_idx = 0;
        for (int k = 0; k < bins_; ++k) {
            while (peak_idx + 1 < peak_count &&
                   std::abs(peaks_[(size_t) peak_idx + 1] - k) <=
                       std::abs(peaks_[(size_t) peak_idx] - k)) {
                ++peak_idx;
            }
            peak_of_bin_[(size_t) k] = peaks_[(size_t) peak_idx];
        }

        const double hop_ratio = (double) hop_ / ana_advance;
        // 先推进所有谱峰的合成相位（非峰锁定依赖它）
        for (int i = 0; i < peak_count; ++i) {
            const int k = peaks_[(size_t) i];
            const double expected =
                2.0 * kPi * (double) k * ana_advance / (double) fft_size_;
            double delta =
                (double) ana_phase[k] - (double) prev_phase[k] - expected;
            delta -= 2.0 * kPi * std::round(delta / (2.0 * kPi));
            const double advance =
                2.0 * kPi * (double) k * (double) hop_ / (double) fft_size_ +
                delta * hop_ratio;
            synth_phase[k] = (float) ((double) synth_phase[k] + advance);
        }
        // 非峰 bin 锁定：合成相位 = 谱峰合成相位 + 分析相对相位
        for (int k = 0; k < bins_; ++k) {
            const int peak = peak_of_bin_[(size_t) k];
            if (peak != k) {
                synth_phase[k] =
                    synth_phase[peak] + (ana_phase[k] - ana_phase[peak]);
            }
        }
    }

    // ---- 配置（configure 后不变）----
    int sample_rate_ = 0;
    int channels_ = 0;
    int fft_size_ = 0;
    int hop_ = 0;
    int bins_ = 0;
    int ring_cap_ = 0;
    FftRadix2 fft_;

    // ---- 跨线程参数 ----
    std::atomic<float> speed_{1.0f};
    std::atomic<float> pitch_{1.0f};
    std::atomic<bool> reset_pending_{false};
    std::atomic<bool> finishing_{false};

    // ---- 音频线程独占状态（预分配，热路径零分配）----
    std::vector<float> window_, in_ring_, ola_ring_;
    std::vector<int16_t> bypass_ring_;
    std::vector<float> prev_phase_, synth_phase_;
    std::vector<float> re_, im_, mag_;
    std::vector<int> peak_of_bin_, peaks_;
    long long total_in_ = 0;
    double ana_pos_ = 0.0;
    double prev_ana_pos_ = 0.0;
    long long syn_next_start_ = 0;
    long long ola_zeroed_up_to_ = 0;
    double resample_pos_ = 0.0;
    double expected_output_ = 0.0;
    std::atomic<long long> produced_total_{0};
    std::atomic<long long> target_total_{-1};
    int bypass_head_ = 0;
    int bypass_count_ = 0;
    bool have_prev_phase_ = false;
    bool was_neutral_ = true;
};

}  // namespace vocoder
}  // namespace yieyu

#endif  // YIEYU_VOCODER_H
