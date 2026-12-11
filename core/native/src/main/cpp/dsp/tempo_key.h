// ---------------------------------------------------------------------------
// BPM + 调性检测内核（纯 C++17，头文件实现，无 JNI、无平台依赖）。
//
// 两条线共用同一帧 FFT（4096 点、hop 1024，44.1kHz 下约 43 帧/秒）：
//   - 节拍：频谱通量（spectral flux，对数幅度半波整流差分）攒成 onset
//     包络，snapshot 时对包络做自相关，在 40..240 BPM 的 lag 区间找峰，
//     叠一个以 120 BPM 为中心的弱先验压倍频/半频歧义；抛物线插值细化。
//   - 调性：同一帧幅度谱折叠成 12 维色度图（chroma，50Hz..5kHz，
//     线性幅度权重（sqrt 会放大五度泛音，主机验证偏五度） + 偏离音高中心的衰减），带慢衰减累积（半衰期约
//     30s，免得前奏定调全曲），snapshot 时与 Krumhansl-Schmuckler
//     大/小调模板做相关，24 个候选取最优，置信度看相关值与次优间隔。
//   - 节拍脉冲：通量超过近 1s 自适应门限且过不应期即记一次 onset，
//     发布强度与帧位置，可视化层据此做衰减脉冲（不另起动画时钟）。
//
// 诚实语义（与波形/假无损同一口径）：数据不够就报未知，绝不编数。
//   - BPM：累积 <10s、onset 太少、包络方差太小（长音/静音/环境声）
//     -> bpm=0（未知）；置信度低也如实给低值，由上层决定显不显示。
//   - 调性：累积 <6s 或色度能量太低 -> key_pc=-1（未知）。
//
// 线程模型：
//   - feed_i16 只在音频线程、串行调用。攒满 hop 才做一次 4096 FFT
//     （约 43 次/秒，单次数万次浮点运算，远低于 1% CPU，假无损同量级）；
//     全部缓冲 configure 时定死，feed 零分配、零锁、零系统调用。
//   - snapshot 在任意非音频线程：自相关/模板相关等贵计算都在这里。
//     与 feed 的共享量全是 relaxed 原子（包络环、色度、脉冲发布区），
//     snapshot 读到新旧混合的一帧只影响估计精度，不影响安全。
//   - reset 只置标志，下一次 feed 开头在音频线程真正清状态；标志置起后
//     snapshot 立即报未知，不把上一首的 BPM/调性串到下一首。
//   - set_accumulation_enabled(false)：缓存命中时用——只跑 onset 脉冲，
//     不再累积包络/色度（不重复算已缓存的 BPM/调性，脉冲仍是实时的）。
//
// 内存：包络环 8192 格原子 float（32KB，约 3 分钟，snapshot 只用最近
// 60s）+ FFT 工作区约 48KB，与曲长无关、恒定。
// ---------------------------------------------------------------------------
#ifndef YIEYU_TEMPO_KEY_H
#define YIEYU_TEMPO_KEY_H

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#include "convolver.h"  // yieyu::FftRadix2（与假无损共用，不另起第二套 FFT）

namespace yieyu {

inline constexpr int kTempoKeyFftSize = 4096;
inline constexpr int kTempoKeyHop = 1024;
/** 包络环容量（格）：44.1kHz 下约 190s，snapshot 只取最近 60s。 */
inline constexpr int kTempoKeyEnvelopeCells = 8192;
inline constexpr float kTempoKeyMinBpm = 40.0f;
inline constexpr float kTempoKeyMaxBpm = 240.0f;
/** BPM 至少累积这么久才给数（自相关要看够多个周期）。 */
inline constexpr float kTempoKeyMinBpmSeconds = 10.0f;
/** 调性至少累积这么久才给数。 */
inline constexpr float kTempoKeyMinKeySeconds = 6.0f;

/**
 * 短时色度快照（和弦估计用）：与调性用的慢累积色度（半衰期约 30s）
 * 分开——和弦几秒一换，慢色度只会糊成全曲平均。短时色度半衰期约
 * 0.35s，且**不受 accumulation 开关影响**（BPM/调性缓存命中关累积
 * 时和弦仍要实时）。估计本身在 Kotlin 侧（模板匹配，可单测），
 * 内核只发布色度向量。
 */
struct ChromaSnapshot {
    /** 12 维色度 0=C..11=B，非负、未归一（尺度随音量）；全 0 = 无声/未知。 */
    float chroma[12] = {};
    /** 短时色度总能量（与 chroma 同尺度）；太低时上层判未知，不编和弦。 */
    float energy = 0.0f;
};

struct TempoKeySnapshot {
    /** BPM；0 = 未知（数据不足/节拍不明显），不要当 0 BPM 显示。 */
    float bpm = 0.0f;
    /** BPM 置信度 0..1（自相关峰高 + 突出度）；bpm=0 时为 0。 */
    float bpm_confidence = 0.0f;
    /** 主音音级 0=C .. 11=B；-1 = 未知。 */
    int key_pc = -1;
    /** 0 = 大调，1 = 小调；key_pc=-1 时无意义。 */
    int key_minor = 0;
    /** 调性置信度 0..1；key_pc=-1 时为 0。 */
    float key_confidence = 0.0f;
    /** 能量 0..1（RMS 慢速 EMA 映射，给情绪歌单打底；静音趋 0）。 */
    float energy = 0.0f;
    /** 已累积分析时长（秒，关累积时冻结）。 */
    float analyzed_seconds = 0.0f;
    /** 最近一次 onset 的强度 0..1；从未触发为 0。 */
    float pulse_strength = 0.0f;
    /** 距最近一次 onset 的秒数；从未触发为 -1。可视化据此衰减。 */
    float pulse_age_seconds = -1.0f;
    /** 累计 onset 次数（诊断/密度估计）。 */
    int64_t onset_count = 0;
};

class TempoKeyCore {
public:
    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 384000) return false;
        if (channels < 1 || channels > 8) return false;
        FftRadix2 fft;
        if (!fft.init(kTempoKeyFftSize)) return false;
        try {
            ring_.assign(kTempoKeyFftSize, 0.0f);
            re_.assign(kTempoKeyFftSize, 0.0f);
            im_.assign(kTempoKeyFftSize, 0.0f);
            window_.assign(kTempoKeyFftSize, 0.0f);
            prev_mag_.assign(kTempoKeyFftSize / 2, 0.0f);
            envelope_ = std::vector<std::atomic<float>>(kTempoKeyEnvelopeCells);
        } catch (...) {
            return false;
        }
        for (int i = 0; i < kTempoKeyFftSize; ++i) {
            window_[static_cast<size_t>(i)] =
                    0.5f - 0.5f * std::cos(2.0f * 3.14159265358979323846f *
                                           static_cast<float>(i) /
                                           static_cast<float>(kTempoKeyFftSize - 1));
        }
        for (auto &cell : envelope_) cell.store(0.0f, std::memory_order_relaxed);
        fft_ = std::move(fft);
        sample_rate_ = sample_rate;
        channels_ = channels;
        // 短时色度衰减：半衰期 0.35s，按 hop 时长折算（与采样率无关地恒定听感）
        short_chroma_decay_ = std::pow(
                0.5, static_cast<double>(kTempoKeyHop) /
                             (static_cast<double>(sample_rate) * 0.35));
        clear_state();
        return true;
    }

    /** 任意线程：置标志，下一次 feed 生效；snapshot 立即报未知。 */
    void reset() { reset_pending_.store(true, std::memory_order_relaxed); }

    /** 缓存命中时关累积：只留 onset 脉冲，不重复算 BPM/调性。 */
    void set_accumulation_enabled(bool enabled) {
        accumulation_.store(enabled, std::memory_order_relaxed);
    }

    int sample_rate() const { return sample_rate_; }

    /**
     * 音频线程喂交错 PCM16（处理前原始输入，与响度/假无损同口径：
     * 自己加的 EQ/混响/倍速不能把节拍调性带偏；本处理器在 Sonic 之前）。
     * @return 消费的帧数；参数非法返回 0。
     */
    int feed_i16(const int16_t *pcm, int frames, int channels) {
        if (pcm == nullptr || frames <= 0 || channels != channels_) return 0;
        if (reset_pending_.exchange(false, std::memory_order_relaxed)) {
            clear_state();
        }
        const float inv = 1.0f / (32768.0f * static_cast<float>(channels));
        for (int f = 0; f < frames; ++f) {
            int32_t acc = 0;
            const int16_t *p = pcm + static_cast<size_t>(f) * channels;
            for (int c = 0; c < channels; ++c) acc += p[c];
            const float mono = static_cast<float>(acc) * inv;
            ring_[static_cast<size_t>(ring_pos_)] = mono;
            ring_pos_ = (ring_pos_ + 1) & (kTempoKeyFftSize - 1);
            sum_sq_ += static_cast<double>(mono) * mono;
            ++fed_local_;
            if (++since_hop_ >= kTempoKeyHop) {
                since_hop_ = 0;
                analyze_frame();
            }
        }
        frames_fed_.store(fed_local_, std::memory_order_relaxed);
        return frames;
    }

    /** 非音频线程取快照；贵计算（自相关/模板相关）都在这里。 */
    TempoKeySnapshot snapshot() const {
        TempoKeySnapshot out;
        if (sample_rate_ <= 0 || reset_pending_.load(std::memory_order_relaxed)) {
            return out;
        }
        const int64_t fed = frames_fed_.load(std::memory_order_relaxed);
        const int64_t feature = feature_frames_.load(std::memory_order_relaxed);
        out.analyzed_seconds =
                static_cast<float>(feature) / static_cast<float>(sample_rate_);
        out.energy = energy_.load(std::memory_order_relaxed);
        out.onset_count = onset_count_.load(std::memory_order_relaxed);
        const int64_t last_onset = last_onset_frame_.load(std::memory_order_relaxed);
        if (last_onset >= 0 && fed >= last_onset) {
            out.pulse_strength = pulse_strength_.load(std::memory_order_relaxed);
            out.pulse_age_seconds = static_cast<float>(fed - last_onset) /
                                    static_cast<float>(sample_rate_);
        }
        estimate_bpm(out);
        estimate_key(out);
        return out;
    }

private:
    void clear_state() {
        std::fill(ring_.begin(), ring_.end(), 0.0f);
        std::fill(prev_mag_.begin(), prev_mag_.end(), 0.0f);
        for (auto &cell : envelope_) cell.store(0.0f, std::memory_order_relaxed);
        for (auto &c : chroma_) c.store(0.0, std::memory_order_relaxed);
        for (auto &c : short_chroma_) c.store(0.0, std::memory_order_relaxed);
        short_chroma_energy_.store(0.0, std::memory_order_relaxed);
        ring_pos_ = 0;
        since_hop_ = 0;
        fed_local_ = 0;
        sum_sq_ = 0.0;
        flux_hist_.fill(0.0f);
        flux_hist_pos_ = 0;
        flux_hist_count_ = 0;
        last_onset_hop_ = -1000000;
        have_prev_ = false;
        frames_fed_.store(0, std::memory_order_relaxed);
        feature_frames_.store(0, std::memory_order_relaxed);
        envelope_count_.store(0, std::memory_order_relaxed);
        onset_count_.store(0, std::memory_order_relaxed);
        last_onset_frame_.store(-1, std::memory_order_relaxed);
        pulse_strength_.store(0.0f, std::memory_order_relaxed);
        energy_.store(0.0f, std::memory_order_relaxed);
        chroma_energy_.store(0.0, std::memory_order_relaxed);
    }

    /** 攒满一个 hop：FFT + 通量 + （累积开时）包络/色度。音频线程。 */
    void analyze_frame() {
        // 环形缓冲按时间序展开 + Hann 窗
        for (int i = 0; i < kTempoKeyFftSize; ++i) {
            const int idx = (ring_pos_ + i) & (kTempoKeyFftSize - 1);
            re_[static_cast<size_t>(i)] =
                    ring_[static_cast<size_t>(idx)] * window_[static_cast<size_t>(i)];
            im_[static_cast<size_t>(i)] = 0.0f;
        }
        fft_.forward(re_.data(), im_.data());

        const float bin_hz = static_cast<float>(sample_rate_) / kTempoKeyFftSize;
        const int flux_lo = std::max(1, static_cast<int>(40.0f / bin_hz));
        const int flux_hi = std::min(kTempoKeyFftSize / 2 - 1,
                                     static_cast<int>(8000.0f / bin_hz));
        const bool accumulate = accumulation_.load(std::memory_order_relaxed);

        double flux = 0.0;
        std::array<double, 12> frame_chroma{};
        frame_chroma.fill(0.0);
        double frame_chroma_energy = 0.0;
        for (int k = 1; k < kTempoKeyFftSize / 2; ++k) {
            const float mag = std::sqrt(re_[static_cast<size_t>(k)] *
                                                re_[static_cast<size_t>(k)] +
                                        im_[static_cast<size_t>(k)] *
                                                im_[static_cast<size_t>(k)]) *
                              (2.0f / kTempoKeyFftSize);
            if (k >= flux_lo && k <= flux_hi && have_prev_) {
                // 对数幅度差分：弱 onset 与强 onset 都看得见，不被响度压扁
                const double d = std::log(static_cast<double>(mag) + 1e-4) -
                                 std::log(static_cast<double>(
                                                  prev_mag_[static_cast<size_t>(k)]) +
                                          1e-4);
                if (d > 0.0) flux += d;
            }
            {
                // 帧色度恒算：短时色度（和弦）不受 accumulation 门控，
                // 长时色度/包络才在下面按 accumulate 累积
                const float freq = bin_hz * static_cast<float>(k);
                if (freq >= 50.0f && freq <= 5000.0f && mag > 1e-5f) {
                    const double midi =
                            69.0 + 12.0 * std::log2(static_cast<double>(freq) / 440.0);
                    const double nearest = std::round(midi);
                    const double dev = std::fabs(midi - nearest);  // 0..0.5 半音
                    // 偏离音高中心越远权重越低（FFT bin 泄漏/泛音串扰）
                    // 低频加权：根音多在低处，五度泛音在高处，压一压串扰
                    const double freq_weight =
                            std::min(2.0, std::sqrt(220.0 / freq));
                    const double w = static_cast<double>(mag) * freq_weight *
                                     (1.0 - dev * 1.2);
                    if (w > 0.0) {
                        const int pc = static_cast<int>(
                                               static_cast<int64_t>(nearest) % 12 + 12) %
                                       12;
                        frame_chroma[static_cast<size_t>(pc)] += w;
                        frame_chroma_energy += w;
                    }
                }
            }
            prev_mag_[static_cast<size_t>(k)] = mag;
        }
        have_prev_ = true;
        const float flux_norm =
                static_cast<float>(flux / std::max(1, flux_hi - flux_lo + 1));

        update_pulse(flux_norm);
        update_energy();

        // 短时色度（和弦）：半衰期约 0.35s，恒更新（见 ChromaSnapshot）
        for (int pc = 0; pc < 12; ++pc) {
            const double prev = short_chroma_[static_cast<size_t>(pc)].load(
                    std::memory_order_relaxed);
            short_chroma_[static_cast<size_t>(pc)].store(
                    prev * short_chroma_decay_ +
                            frame_chroma[static_cast<size_t>(pc)],
                    std::memory_order_relaxed);
        }
        short_chroma_energy_.store(
                short_chroma_energy_.load(std::memory_order_relaxed) *
                                short_chroma_decay_ +
                        frame_chroma_energy,
                std::memory_order_relaxed);

        if (!accumulate) return;
        feature_frames_.store(feature_frames_.load(std::memory_order_relaxed) +
                                      kTempoKeyHop,
                              std::memory_order_relaxed);
        const int64_t cell = envelope_count_.load(std::memory_order_relaxed);
        envelope_[static_cast<size_t>(cell % kTempoKeyEnvelopeCells)].store(
                flux_norm, std::memory_order_relaxed);
        envelope_count_.store(cell + 1, std::memory_order_relaxed);

        // 色度慢衰减累积：半衰期约 1300 hop（44.1kHz 下约 30s）
        constexpr double kChromaDecay = 0.99947;
        for (int pc = 0; pc < 12; ++pc) {
            const double prev = chroma_[static_cast<size_t>(pc)].load(
                    std::memory_order_relaxed);
            chroma_[static_cast<size_t>(pc)].store(
                    prev * kChromaDecay + frame_chroma[static_cast<size_t>(pc)],
                    std::memory_order_relaxed);
        }
        chroma_energy_.store(
                chroma_energy_.load(std::memory_order_relaxed) * kChromaDecay +
                        frame_chroma_energy,
                std::memory_order_relaxed);
    }

    /** onset 脉冲：通量超近 1s 自适应门限 + 不应期，发布强度/位置。 */
    void update_pulse(float flux) {
        double mean = 0.0;
        const int n = flux_hist_count_;
        for (int i = 0; i < n; ++i) mean += flux_hist_[static_cast<size_t>(i)];
        if (n > 0) mean /= n;
        const int64_t hop_index = fed_local_ / kTempoKeyHop;
        const int refractory_hops =
                std::max(4, sample_rate_ / kTempoKeyHop / 4);  // 约 250ms
        const double threshold = mean * 1.9 + 0.004;
        if (n >= 8 && flux > threshold &&
            hop_index - last_onset_hop_ >= refractory_hops) {
            last_onset_hop_ = hop_index;
            const double strength =
                    std::clamp((flux - threshold) / (threshold + 0.01), 0.15, 1.0);
            pulse_strength_.store(static_cast<float>(strength),
                                  std::memory_order_relaxed);
            last_onset_frame_.store(fed_local_, std::memory_order_relaxed);
            onset_count_.store(onset_count_.load(std::memory_order_relaxed) + 1,
                               std::memory_order_relaxed);
        }
        flux_hist_[static_cast<size_t>(flux_hist_pos_)] = flux;
        flux_hist_pos_ = (flux_hist_pos_ + 1) % static_cast<int>(flux_hist_.size());
        if (flux_hist_count_ < static_cast<int>(flux_hist_.size())) {
            ++flux_hist_count_;
        }
    }

    /** 能量：hop RMS 的慢速 EMA 映射到 0..1（-45dBFS..-5dBFS）。 */
    void update_energy() {
        const double rms = std::sqrt(sum_sq_ / kTempoKeyHop);
        sum_sq_ = 0.0;
        const double db = 20.0 * std::log10(rms + 1e-9);
        const double target = std::clamp((db + 45.0) / 40.0, 0.0, 1.0);
        const double prev = energy_.load(std::memory_order_relaxed);
        energy_.store(static_cast<float>(prev + (target - prev) * 0.05),
                      std::memory_order_relaxed);
    }

public:
    /** 短时色度快照（和弦估计 2Hz 取）：只读发布区，零贵计算。 */
    ChromaSnapshot chroma_snapshot() const {
        ChromaSnapshot out;
        if (sample_rate_ <= 0 || reset_pending_.load(std::memory_order_relaxed)) {
            return out;
        }
        for (int pc = 0; pc < 12; ++pc) {
            out.chroma[pc] = static_cast<float>(
                    short_chroma_[static_cast<size_t>(pc)].load(
                            std::memory_order_relaxed));
        }
        out.energy = static_cast<float>(
                short_chroma_energy_.load(std::memory_order_relaxed));
        return out;
    }

    /** 脉冲专用快照（可视化 20fps 取）：只读发布区，不跑自相关/模板相关。 */
    TempoKeySnapshot pulse_snapshot() const {
        TempoKeySnapshot out;
        if (sample_rate_ <= 0 || reset_pending_.load(std::memory_order_relaxed)) {
            return out;
        }
        const int64_t fed = frames_fed_.load(std::memory_order_relaxed);
        const int64_t last_onset = last_onset_frame_.load(std::memory_order_relaxed);
        out.onset_count = onset_count_.load(std::memory_order_relaxed);
        if (last_onset >= 0 && fed >= last_onset) {
            out.pulse_strength = pulse_strength_.load(std::memory_order_relaxed);
            out.pulse_age_seconds = static_cast<float>(fed - last_onset) /
                                    static_cast<float>(sample_rate_);
        }
        return out;
    }

private:
    void estimate_bpm(TempoKeySnapshot &out) const {
        if (out.analyzed_seconds < kTempoKeyMinBpmSeconds) return;
        if (out.onset_count < 8) return;
        const double hop_rate =
                static_cast<double>(sample_rate_) / kTempoKeyHop;  // 格/秒
        const int64_t total = envelope_count_.load(std::memory_order_relaxed);
        const int64_t want = std::min<int64_t>(
                total, std::min<int64_t>(kTempoKeyEnvelopeCells,
                                         static_cast<int64_t>(60.0 * hop_rate)));
        if (want < static_cast<int64_t>(kTempoKeyMinBpmSeconds * hop_rate)) return;
        // 拷贝最近 want 格（环形展开），减均值
        std::vector<double> env;
        try {
            env.resize(static_cast<size_t>(want));
        } catch (...) {
            return;
        }
        double mean = 0.0;
        for (int64_t i = 0; i < want; ++i) {
            const int64_t cell = total - want + i;
            const double v = envelope_[static_cast<size_t>(
                                               cell % kTempoKeyEnvelopeCells)]
                                     .load(std::memory_order_relaxed);
            env[static_cast<size_t>(i)] = v;
            mean += v;
        }
        mean /= static_cast<double>(want);
        double energy = 0.0;
        for (double &v : env) {
            v -= mean;
            energy += v * v;
        }
        // 包络几乎没起伏（长音/静音/纯环境声）：如实未知，不硬凑 BPM
        if (energy < 1e-9) return;

        const int lag_min = std::max(
                2, static_cast<int>(std::floor(60.0 * hop_rate / kTempoKeyMaxBpm)));
        const int lag_max = std::min(
                static_cast<int>(want / 2),
                static_cast<int>(std::ceil(60.0 * hop_rate / kTempoKeyMinBpm)));
        if (lag_max <= lag_min) return;

        auto score_at = [&](int lag) {
            double acc = 0.0;
            const int64_t n = want - lag;
            for (int64_t i = 0; i < n; ++i) {
                acc += env[static_cast<size_t>(i)] *
                       env[static_cast<size_t>(i + lag)];
            }
            const double r = acc / energy;  // 归一化自相关 -1..1
            const double bpm = 60.0 * hop_rate / lag;
            // 弱先验：中心 120 BPM，每倍频程衰减到约 0.61，压倍频歧义
            const double oct = std::log2(bpm / 120.0);
            const double prior = std::exp(-0.5 * oct * oct);
            return r * prior;
        };

        int best_lag = lag_min;
        double best = -1e9;
        double score_sum = 0.0;
        for (int lag = lag_min; lag <= lag_max; ++lag) {
            const double s = score_at(lag);
            score_sum += std::max(0.0, s);
            if (s > best) {
                best = s;
                best_lag = lag;
            }
        }
        const double mean_score =
                score_sum / static_cast<double>(lag_max - lag_min + 1);
        // 置信度：峰本身要够高，且要明显突出于平均水平
        const double prominence =
                mean_score > 1e-9 ? best / (mean_score * 3.0) : 1.0;
        const double confidence = std::clamp(
                std::clamp((best - 0.08) / 0.55, 0.0, 1.0) *
                        std::clamp(prominence, 0.0, 1.0),
                0.0, 1.0);
        if (confidence < 0.12) return;  // 节拍不明显：未知，不编数

        // 抛物线插值细化 lag（格分辨率 23ms，不细化 BPM 会跳档）
        double refined_lag = best_lag;
        if (best_lag > lag_min && best_lag < lag_max) {
            const double a = score_at(best_lag - 1);
            const double b = best;
            const double c = score_at(best_lag + 1);
            const double denom = a - 2.0 * b + c;
            if (std::fabs(denom) > 1e-12) {
                refined_lag += std::clamp(0.5 * (a - c) / denom, -0.5, 0.5);
            }
        }
        out.bpm = static_cast<float>(60.0 * hop_rate / refined_lag);
        out.bpm_confidence = static_cast<float>(confidence);
    }

    void estimate_key(TempoKeySnapshot &out) const {
        if (out.analyzed_seconds < kTempoKeyMinKeySeconds) return;
        if (chroma_energy_.load(std::memory_order_relaxed) < 1.0) return;
        std::array<double, 12> chroma{};
        double sum = 0.0;
        for (int pc = 0; pc < 12; ++pc) {
            chroma[static_cast<size_t>(pc)] =
                    chroma_[static_cast<size_t>(pc)].load(
                            std::memory_order_relaxed);
            sum += chroma[static_cast<size_t>(pc)];
        }
        if (sum <= 0.0) return;
        // Krumhansl-Schmuckler 调性模板（主音起）
        static constexpr double kMajor[12] = {6.35, 2.23, 3.48, 2.33, 4.38, 4.09,
                                              2.52, 5.19, 2.39, 3.66, 2.29, 2.88};
        static constexpr double kMinor[12] = {6.33, 2.68, 3.52, 5.38, 2.60, 3.53,
                                              2.54, 4.75, 3.98, 2.69, 3.34, 3.17};
        auto correlation = [&](const double *profile, int tonic) {
            double mp = 0.0, mc = 0.0;
            for (int i = 0; i < 12; ++i) {
                mp += profile[i];
                mc += chroma[static_cast<size_t>((tonic + i) % 12)];
            }
            mp /= 12.0;
            mc /= 12.0;
            double num = 0.0, dp = 0.0, dc = 0.0;
            for (int i = 0; i < 12; ++i) {
                const double a = profile[i] - mp;
                const double b = chroma[static_cast<size_t>((tonic + i) % 12)] - mc;
                num += a * b;
                dp += a * a;
                dc += b * b;
            }
            if (dp <= 0.0 || dc <= 0.0) return -1.0;
            return num / std::sqrt(dp * dc);
        };

        double best = -2.0, second = -2.0;
        int best_pc = -1, best_minor = 0;
        for (int tonic = 0; tonic < 12; ++tonic) {
            for (int minor = 0; minor <= 1; ++minor) {
                const double r = correlation(minor ? kMinor : kMajor, tonic);
                if (r > best) {
                    second = best;
                    best = r;
                    best_pc = tonic;
                    best_minor = minor;
                } else if (r > second) {
                    second = r;
                }
            }
        }
        // 置信度：相关本身 + 与次优的间隔（平行大小调常贴身，间隔小就降）
        const double margin = best - second;
        const double confidence = std::clamp(
                std::clamp((best - 0.25) / 0.65, 0.0, 1.0) * 0.7 +
                        std::clamp(margin / 0.18, 0.0, 1.0) * 0.3,
                0.0, 1.0);
        if (best < 0.35 || confidence < 0.18) return;  // 判不了就未知
        out.key_pc = best_pc;
        out.key_minor = best_minor;
        out.key_confidence = static_cast<float>(confidence);
    }

    int sample_rate_ = 0;
    int channels_ = 0;
    FftRadix2 fft_;
    std::vector<float> ring_, re_, im_, window_, prev_mag_;
    std::vector<std::atomic<float>> envelope_;
    std::array<std::atomic<double>, 12> chroma_{};
    std::array<std::atomic<double>, 12> short_chroma_{};
    double short_chroma_decay_ = 0.95;

    // 音频线程独占状态
    int ring_pos_ = 0;
    int since_hop_ = 0;
    int64_t fed_local_ = 0;  // frames_fed_ 的音频线程本地镜像，块尾发布
    double sum_sq_ = 0.0;
    bool have_prev_ = false;
    std::array<float, 48> flux_hist_{};  // 约 1.1s（44.1kHz）
    int flux_hist_pos_ = 0;
    int flux_hist_count_ = 0;
    int64_t last_onset_hop_ = -1000000;

    // 跨线程发布区（relaxed 原子）
    std::atomic<bool> reset_pending_{false};
    std::atomic<bool> accumulation_{true};
    std::atomic<int64_t> frames_fed_{0};
    std::atomic<int64_t> feature_frames_{0};
    std::atomic<int64_t> envelope_count_{0};
    std::atomic<int64_t> onset_count_{0};
    std::atomic<int64_t> last_onset_frame_{-1};
    std::atomic<float> pulse_strength_{0.0f};
    std::atomic<float> energy_{0.0f};
    std::atomic<double> chroma_energy_{0.0};
    std::atomic<double> short_chroma_energy_{0.0};
};

}  // namespace yieyu

#endif  // YIEYU_TEMPO_KEY_H
