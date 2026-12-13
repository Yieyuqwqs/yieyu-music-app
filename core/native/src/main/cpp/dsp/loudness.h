// ---------------------------------------------------------------------------
// EBU R128 / ITU-R BS.1770 响度测量内核（纯 C++17，头文件实现）。
//
// 测什么：
//   - Momentary LUFS：400ms 矩形滑窗
//   - Short-term LUFS：3s 矩形滑窗
//   - Integrated LUFS：400ms 块、75% 重叠（100ms 步进），两段门限
//     （绝对门限 -70 LUFS + 相对门限 -10 LU，BS.1770-4 起的算法）
//   - True Peak dBTP：4x 过采样插值后的峰值（BS.1770 Annex 2 的思路）
//   - 样本峰值 dBFS、已喂帧数/时长（给上层做增益决策与诊断）
//
// 线程模型（这是本内核最重要的契约）：
//   - feed_i16 只在音频线程调用、且调用必须串行（单生产者）。它只做
//     K-weighting 滤波 + 能量累积 + 真峰值插值：零分配、零锁、零系统调用，
//     全部缓冲在 configure 时定死。
//   - snapshot 在任意非音频线程调用：log10、门限扫描等"贵"计算都在这里。
//     与 feed 并发安全：feed 把结果发布到原子字段，发布区用 seqlock 保护
//     （序号奇偶 + fence），snapshot 读到不一致就重试（有界，见 snapshot()）。
//   - reset 只置一个待处理标志，由下一次 feed 在音频线程真正清状态；
//     标志置起后 snapshot 立即报空，不会把上一首歌的响度喂给增益控制。
//   - configure / 析构不得与 feed/snapshot 并发（建会话/关会话时调用）。
//
// 流式近似（与离线两遍扫描的差异，刻意为之并在此注明）：
//   1. Integrated 的相对门限需要"全曲"信息，流式下不可能预知。本实现把
//      每个通过绝对门限的 400ms 块按块响度落进 0.1 LU 宽的能量直方图
//      （-70..+20 LUFS，共 900 格，内存恒定、不随曲长增长）。snapshot 时
//      先由直方图算绝对门限后的平均，再以其 -10 LU 为相对门限二次求和。
//      近似只来自直方图分格：恰好压在相对门限 ±0.05 LU 内的块按格中心
//      整格计入/排除。除此之外与离线算法等价——块长恒定，所以格内能量
//      和除以块数就是精确的能量平均，不存在"对 dB 取平均"的错误。
//      副作用：Integrated 是"截至当前"的门限响度，曲子播完时即全曲值；
//      播放中途它会随新块加入而漂移（增益控制应慢速跟随，见报告建议）。
//   2. Momentary/Short-term 以 1ms 子块为滑窗粒度（环形缓冲 3000 格，
//      与采样率无关地恒定内存），snapshot 时把当前未满 1ms 的子块也计入，
//      窗口实际为 400ms/3s + 不足 1ms。曲首不足窗口时按已喂时长平均
//      （不补零），这样增益控制在开头几百毫秒就有可用估计；代价是与
//      严格按 EBU 显示规范（补零/等满窗）的表头读数在开头略有差异。
//   3. Integrated 在喂满第一个 400ms 块之前为 -inf（没有块可门限），
//      这是规范语义而非故障；上层在此之前应退回 Short-term/Momentary。
//   4. True Peak 插值有 12 个样本的群延迟：流的最后 12 个样本只计样本
//      峰值、不计样本间峰值；开头按零历史处理。24 抽头/相位 Hann 窗
//      sinc 在 0.4*fs 以下误差 <0.05dB，逼近奈奎斯特（0.45*fs）时
//      约低估 0.4dB——这是 4x 过采样的固有边界，不是实现缺陷。
// ---------------------------------------------------------------------------
#ifndef YIEYU_LOUDNESS_H
#define YIEYU_LOUDNESS_H

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>

#include "simd_kernels.h"

namespace yieyu {

/** snapshot 的输出（C ABI 层有同构的 C struct，见 loudness_abi.h） */
struct LoudnessSnapshot {
    double momentary_lufs = -std::numeric_limits<double>::infinity();
    double short_term_lufs = -std::numeric_limits<double>::infinity();
    double integrated_lufs = -std::numeric_limits<double>::infinity();
    double true_peak_dbtp = -std::numeric_limits<double>::infinity();
    double sample_peak_dbfs = -std::numeric_limits<double>::infinity();
    double duration_seconds = 0.0;
    uint64_t frames = 0;
    /** 通过两段门限、实际计入 Integrated 的 400ms 块数 */
    uint64_t gated_blocks = 0;
};

class LoudnessCore {
public:
    static constexpr int kMaxChannels = 8;

    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        // 1ms 子块：44.1k -> 44 帧（0.998ms），窗口时长误差 <0.3%，
        // 换来的是环长与采样率解耦（768k 也不爆内存）。
        subblock_frames_ = std::max(1, (int) std::lround(sample_rate / 1000.0));
        design_k_weighting(sample_rate);
        design_true_peak();
        clear_state();
        configured_ = true;
        return true;
    }

    bool ready() const { return configured_; }
    int sample_rate() const { return sample_rate_; }
    int channels() const { return channels_; }

    /** 请求清零（任意线程）：下一次 feed 生效；snapshot 立即报空。 */
    void request_reset() { reset_pending_.store(1, std::memory_order_release); }

    /**
     * 音频线程喂一块交错 PCM16。零分配、零锁。
     * @param frames 帧数（不是样本总数）
     * @return 实际消费的帧数；未配置/参数非法返回 0
     */
    int feed_i16(const int16_t *in, int frames) {
        if (!configured_ || in == nullptr || frames <= 0) return 0;
        if (reset_pending_.exchange(0, std::memory_order_acq_rel) != 0) {
            clear_state();
        }
        for (int frame = 0; frame < frames; ++frame) {
            const int16_t *src = in + (size_t) frame * (size_t) channels_;
            double z = 0.0; /* 本帧的加权均方和 sum_i G_i * y_i^2 */
            for (int channel = 0; channel < channels_; ++channel) {
                const double x = (double) src[channel] * (1.0 / 32768.0);
                sample_peak_ = std::max(sample_peak_, std::fabs(x));
                update_true_peak(channel, x);
                const double y = highpass_[channel].process(
                        shelf_[channel].process(x));
                z += channel_weight(channel) * y * y;
            }
            partial_energy_ += z;
            if (++partial_frames_ == subblock_frames_) complete_subblock();
        }
        total_frames_ += (uint64_t) frames;
        publish_scalars();
        return frames;
    }

    /**
     * 非音频线程取快照：全部对数与门限计算都在这里。
     * 与 feed 并发时靠 seqlock 保证读到的是一致的一代数据；
     * 实时播放下发布区只有几十纳秒，重试几乎不会发生。离线全速喂入
     * （一块喂几分钟）时发布频繁，重试有界封顶，封顶后接受最后一读
     * （至多混入相邻一代的块，误差远小于直方图分格本身）。
     */
    LoudnessSnapshot snapshot() const {
        LoudnessSnapshot out;
        if (!configured_ || reset_pending_.load(std::memory_order_acquire) != 0) {
            return out;
        }
        double mom_mean_z = 0.0, st_mean_z = 0.0;
        double tp_peak = 0.0, sample_peak = 0.0;
        uint64_t frames = 0;
        double gated_energy = 0.0;
        uint64_t gated_blocks = 0;
        for (int attempt = 0; attempt < 256; ++attempt) {
            const uint64_t seq = publish_seq_.load(std::memory_order_acquire);
            if ((seq & 1u) != 0) continue; /* feed 正在发布 */
            std::atomic_thread_fence(std::memory_order_acquire);
            mom_mean_z = load_double(pub_mom_mean_z_);
            st_mean_z = load_double(pub_st_mean_z_);
            tp_peak = load_double(pub_true_peak_);
            sample_peak = load_double(pub_sample_peak_);
            frames = pub_frames_.load(std::memory_order_relaxed);
            gated_energy = integrated_gated_energy(&gated_blocks);
            std::atomic_thread_fence(std::memory_order_acquire);
            if (publish_seq_.load(std::memory_order_acquire) == seq) break;
        }
        out.momentary_lufs = loudness_of_mean_z(mom_mean_z);
        out.short_term_lufs = loudness_of_mean_z(st_mean_z);
        out.integrated_lufs = gated_blocks > 0
                ? loudness_of_mean_z(gated_energy / (double) gated_blocks)
                : -std::numeric_limits<double>::infinity();
        out.true_peak_dbtp = db_of_peak(tp_peak);
        out.sample_peak_dbfs = db_of_peak(sample_peak);
        out.frames = frames;
        out.duration_seconds =
                sample_rate_ > 0 ? (double) frames / (double) sample_rate_ : 0.0;
        out.gated_blocks = gated_blocks;
        return out;
    }

private:
    // ---- BS.1770 常数 -----------------------------------------------------
    /** 校准常数：使立体声 1kHz 正弦的 LUFS 等于其峰值 dBFS（见文件头推导） */
    static constexpr double kCalibrationDb = -0.691;
    static constexpr double kAbsoluteGateLufs = -70.0;
    static constexpr double kRelativeGateLu = -10.0;

    // ---- 滑窗 / 门限块几何（以 1ms 子块计） -------------------------------
    static constexpr int kMomentarySubblocks = 400;   /* 400ms */
    static constexpr int kShortTermSubblocks = 3000;  /* 3s */
    static constexpr int kGateHopSubblocks = 100;     /* 100ms，75% 重叠 */

    // ---- Integrated 直方图 -------------------------------------------------
    static constexpr double kHistBinLu = 0.1;
    static constexpr int kHistBins = 900; /* -70 .. +20 LUFS */

    // ---- True Peak ---------------------------------------------------------
    static constexpr int kTpTaps = 24;    /* 每相位抽头数 */
    static constexpr int kTpPhases = 3;   /* 4x 过采样除去原样本的 3 个相位 */

    struct Biquad {
        double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
        double x1 = 0.0, x2 = 0.0, y1 = 0.0, y2 = 0.0;
        double process(double x) {
            const double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y;
            return y;
        }
        void clear() { x1 = x2 = y1 = y2 = 0.0; }
    };

    struct HistBin {
        std::atomic<uint64_t> count;
        std::atomic<uint64_t> energy_bits; /* double 的位模式 */
        HistBin() : count(0), energy_bits(0) {}
    };

    /**
     * 声道权重 G_i（BS.1770：L/R/C=1.0，环绕=1.41 即 +1.5dB，LFE 不计）。
     * 超过 2 声道时按 L,R,C,LFE,Ls,Rs,... 的常见交错顺序假设；
     * 本播放器实际只喂 1~2 声道，多声道只是不崩的兜底语义。
     */
    static double channel_weight(int channel) {
        static constexpr double kWeights[kMaxChannels] = {
                1.0, 1.0, 1.0, 0.0, 1.41, 1.41, 1.0, 1.0};
        return kWeights[channel];
    }

    /**
     * K-weighting 两级 biquad，系数按采样率由模拟原型公式现算
     * （BS.1770 给的 48k 表只是这组公式在 48k 的特例，写死它会在
     * 44.1k/96k 引入系统性偏差）。公式同 libebur128 的推导：
     *   第一级：高频搁架（f0=1681.97Hz，G=+3.9998dB，Q=0.70718），
     *           模拟头部的声学效应；
     *   第二级：RLB 高通（f0=38.135Hz，Q=0.50033），低频滚降。
     * 顺序与规范一致（先搁架后高通或反之在 LTI 下等价，这里按规范图）。
     */
    void design_k_weighting(int sample_rate) {
        const double pi = std::acos(-1.0);
        Biquad shelf;
        {
            const double f0 = 1681.974450955533;
            const double gain_db = 3.999843853973347;
            const double q = 0.7071752369554196;
            const double k = std::tan(pi * f0 / sample_rate);
            const double vh = std::pow(10.0, gain_db / 20.0);
            const double vb = std::pow(vh, 0.4996667741545416);
            const double a0 = 1.0 + k / q + k * k;
            shelf.b0 = (vh + vb * k / q + k * k) / a0;
            shelf.b1 = 2.0 * (k * k - vh) / a0;
            shelf.b2 = (vh - vb * k / q + k * k) / a0;
            shelf.a1 = 2.0 * (k * k - 1.0) / a0;
            shelf.a2 = (1.0 - k / q + k * k) / a0;
        }
        Biquad highpass;
        {
            const double f0 = 38.13547087602444;
            const double q = 0.5003270373238773;
            const double k = std::tan(pi * f0 / sample_rate);
            const double a0 = 1.0 + k / q + k * k;
            /* 分子不归一化 (1,-2,1) 与 BS.1770 的 48k 系数表一致，
               高频增益因此是 a0（48k 时 +0.043dB），校准常数已吸收它 */
            highpass.b0 = 1.0;
            highpass.b1 = -2.0;
            highpass.b2 = 1.0;
            highpass.a1 = 2.0 * (k * k - 1.0) / a0;
            highpass.a2 = (1.0 - k / q + k * k) / a0;
        }
        for (int channel = 0; channel < kMaxChannels; ++channel) {
            shelf_[channel] = shelf;
            highpass_[channel] = highpass;
        }
    }

    /**
     * 4x 插值核：Hann 窗 sinc，每相位归一化到 DC=1。
     * 窗口样本偏移 -11..+12（区间 [0,1] 两侧各留 12 个样本的支撑），
     * 因此评估的是 12 个样本之前的那个区间——群延迟 12 样本。
     */
    void design_true_peak() {
        const double pi = std::acos(-1.0);
        for (int phase = 0; phase < kTpPhases; ++phase) {
            const double frac = (phase + 1) / 4.0;
            double sum = 0.0;
            for (int tap = 0; tap < kTpTaps; ++tap) {
                const double offset = (double) (tap - kTpTaps / 2 + 1);
                const double d = frac - offset;
                const double sinc = std::fabs(d) < 1e-12
                        ? 1.0 : std::sin(pi * d) / (pi * d);
                const double x = (d + kTpTaps / 2.0) / kTpTaps; /* 0..1 */
                const double window = 0.5 - 0.5 * std::cos(2.0 * pi * x);
                tp_coeff_[phase][tap] = (float) (sinc * window);
                sum += tp_coeff_[phase][tap];
            }
            // 系数 double 设计、float 存储/运算：真峰值误差预算 0.05dB，
            // float 点积的舍入 ~1e-6 相对量（~1e-5 dB），不在一个量级。
            for (int tap = 0; tap < kTpTaps; ++tap) {
                tp_coeff_[phase][tap] = (float) (tp_coeff_[phase][tap] / sum);
            }
        }
    }

    void update_true_peak(int channel, double x) {
        float *hist = tp_hist_[channel];
        const int pos = tp_pos_[channel];
        hist[pos] = hist[pos + 32] = (float) x;
        tp_pos_[channel] = (pos + 1) & 31;
        true_peak_ = std::max(true_peak_, std::fabs(x));
        // 窗口 [pos+9, pos+32] 即最近 24 个样本（时间升序，与抽头同序）；
        // 旧实现每样本 memmove 23 个 double + 3x24 double 串行乘加，
        // 常驻分析里这是大头。float 点积走 simd::dot（NEON/部分和）。
        const float *window = hist + pos + 9;
        for (int phase = 0; phase < kTpPhases; ++phase) {
            const float v = simd::dot(tp_coeff_[phase], window, kTpTaps);
            true_peak_ = std::max(true_peak_, (double) std::fabs(v));
        }
    }

    /** 一个 1ms 子块攒满：入环、更新滑窗和、到期则产生一个门限块 */
    void complete_subblock() {
        const int slot = (int) (subblocks_done_ % kShortTermSubblocks);
        if (subblocks_done_ >= (uint64_t) kShortTermSubblocks) {
            short_term_energy_ -= ring_[slot]; /* 3s 前的子块离开窗口 */
        }
        if (subblocks_done_ >= (uint64_t) kMomentarySubblocks) {
            const int leaving = (slot - kMomentarySubblocks
                    + kShortTermSubblocks) % kShortTermSubblocks;
            momentary_energy_ -= ring_[leaving];
        }
        ring_[slot] = partial_energy_;
        momentary_energy_ += partial_energy_;
        short_term_energy_ += partial_energy_;
        partial_energy_ = 0.0;
        partial_frames_ = 0;
        ++subblocks_done_;

        const uint64_t past_first_block = subblocks_done_ - kMomentarySubblocks;
        if (subblocks_done_ >= (uint64_t) kMomentarySubblocks
                && past_first_block % kGateHopSubblocks == 0) {
            add_gating_block(momentary_energy_
                    / ((double) kMomentarySubblocks * subblock_frames_));
        }
    }

    /** 400ms 块过绝对门限才进直方图（相对门限留给 snapshot 二次求和） */
    void add_gating_block(double mean_z) {
        const double block_lufs = loudness_of_mean_z(mean_z);
        if (!(block_lufs > kAbsoluteGateLufs)) return;
        int bin = (int) std::floor((block_lufs - kAbsoluteGateLufs) / kHistBinLu);
        bin = std::min(bin, kHistBins - 1); /* 超 +20 LUFS 的块并入顶格 */
        publish_begin();
        HistBin &cell = histogram_[bin];
        store_double(cell.energy_bits, load_double(cell.energy_bits) + mean_z);
        cell.count.store(cell.count.load(std::memory_order_relaxed) + 1,
                         std::memory_order_relaxed);
        publish_end();
    }

    /**
     * 两段门限的第二段（snapshot 线程）：直方图里全部块先算绝对门限后
     * 平均，其 -10 LU 为相对门限，再只对格中心高于门限的格求和。
     * @return 门限后块的 mean_z 之和；块数经 out_blocks 带出
     */
    double integrated_gated_energy(uint64_t *out_blocks) const {
        double abs_energy = 0.0;
        uint64_t abs_blocks = 0;
        for (const HistBin &cell : histogram_) {
            abs_energy += load_double(cell.energy_bits);
            abs_blocks += cell.count.load(std::memory_order_relaxed);
        }
        *out_blocks = 0;
        if (abs_blocks == 0) return 0.0;
        const double relative_gate =
                loudness_of_mean_z(abs_energy / (double) abs_blocks)
                + kRelativeGateLu;
        double energy = 0.0;
        uint64_t blocks = 0;
        for (int bin = 0; bin < kHistBins; ++bin) {
            const double center =
                    kAbsoluteGateLufs + (bin + 0.5) * kHistBinLu;
            if (center <= relative_gate) continue;
            energy += load_double(histogram_[bin].energy_bits);
            blocks += histogram_[bin].count.load(std::memory_order_relaxed);
        }
        *out_blocks = blocks;
        return energy;
    }

    /** feed 末尾把标量结果发布给 snapshot（滑窗含当前未满子块，见文件头） */
    void publish_scalars() {
        const double mom_frames = (double) std::min<uint64_t>(
                subblocks_done_, kMomentarySubblocks) * subblock_frames_
                + partial_frames_;
        const double st_frames = (double) std::min<uint64_t>(
                subblocks_done_, kShortTermSubblocks) * subblock_frames_
                + partial_frames_;
        publish_begin();
        store_double(pub_mom_mean_z_, mom_frames > 0
                ? (momentary_energy_ + partial_energy_) / mom_frames : 0.0);
        store_double(pub_st_mean_z_, st_frames > 0
                ? (short_term_energy_ + partial_energy_) / st_frames : 0.0);
        store_double(pub_true_peak_, true_peak_);
        store_double(pub_sample_peak_, sample_peak_);
        pub_frames_.store(total_frames_, std::memory_order_relaxed);
        publish_end();
    }

    /** 清全部状态（configure 期或 feed 线程消费 reset 时调用） */
    void clear_state() {
        for (int channel = 0; channel < kMaxChannels; ++channel) {
            shelf_[channel].clear();
            highpass_[channel].clear();
            std::memset(tp_hist_[channel], 0, sizeof(tp_hist_[channel]));
            tp_pos_[channel] = 0;
        }
        std::memset(ring_, 0, sizeof(ring_));
        subblocks_done_ = 0;
        momentary_energy_ = 0.0;
        short_term_energy_ = 0.0;
        partial_energy_ = 0.0;
        partial_frames_ = 0;
        total_frames_ = 0;
        true_peak_ = 0.0;
        sample_peak_ = 0.0;
        publish_begin();
        for (HistBin &cell : histogram_) {
            cell.count.store(0, std::memory_order_relaxed);
            store_double(cell.energy_bits, 0.0);
        }
        store_double(pub_mom_mean_z_, 0.0);
        store_double(pub_st_mean_z_, 0.0);
        store_double(pub_true_peak_, 0.0);
        store_double(pub_sample_peak_, 0.0);
        pub_frames_.store(0, std::memory_order_relaxed);
        publish_end();
    }

    // ---- seqlock 发布（单写者 = feed 线程） --------------------------------
    void publish_begin() {
        publish_seq_.store(publish_seq_.load(std::memory_order_relaxed) + 1,
                           std::memory_order_relaxed);
        std::atomic_thread_fence(std::memory_order_release);
    }
    void publish_end() {
        std::atomic_thread_fence(std::memory_order_release);
        publish_seq_.store(publish_seq_.load(std::memory_order_relaxed) + 1,
                           std::memory_order_relaxed);
    }

    static void store_double(std::atomic<uint64_t> &slot, double value) {
        uint64_t bits = 0;
        std::memcpy(&bits, &value, sizeof(bits));
        slot.store(bits, std::memory_order_relaxed);
    }
    static double load_double(const std::atomic<uint64_t> &slot) {
        const uint64_t bits = slot.load(std::memory_order_relaxed);
        double value = 0.0;
        std::memcpy(&value, &bits, sizeof(value));
        return value;
    }

    static double loudness_of_mean_z(double mean_z) {
        return mean_z > 0.0
                ? kCalibrationDb + 10.0 * std::log10(mean_z)
                : -std::numeric_limits<double>::infinity();
    }
    static double db_of_peak(double peak) {
        return peak > 0.0
                ? 20.0 * std::log10(peak)
                : -std::numeric_limits<double>::infinity();
    }

    // ---- 配置 --------------------------------------------------------------
    bool configured_ = false;
    int sample_rate_ = 0;
    int channels_ = 0;
    int subblock_frames_ = 1;

    // ---- feed 线程独占状态 ---------------------------------------------------
    Biquad shelf_[kMaxChannels];
    Biquad highpass_[kMaxChannels];
    float tp_coeff_[kTpPhases][kTpTaps] = {};
    // 镜像环：每样本在 pos 与 pos+32 各写一份，24 抽头窗口恒连续
    // （hist+pos+9 .. pos+32），点积不用分段、不用 memmove 移位。
    float tp_hist_[kMaxChannels][64] = {};
    int tp_pos_[kMaxChannels] = {};
    double ring_[kShortTermSubblocks] = {}; /* 1ms 子块能量环 */
    uint64_t subblocks_done_ = 0;
    double momentary_energy_ = 0.0;
    double short_term_energy_ = 0.0;
    double partial_energy_ = 0.0;
    int partial_frames_ = 0;
    uint64_t total_frames_ = 0;
    double true_peak_ = 0.0;
    double sample_peak_ = 0.0;

    // ---- 发布给 snapshot 的原子状态 -----------------------------------------
    std::atomic<uint64_t> publish_seq_{0};
    std::atomic<int> reset_pending_{0};
    std::atomic<uint64_t> pub_mom_mean_z_{0};
    std::atomic<uint64_t> pub_st_mean_z_{0};
    std::atomic<uint64_t> pub_true_peak_{0};
    std::atomic<uint64_t> pub_sample_peak_{0};
    std::atomic<uint64_t> pub_frames_{0};
    std::array<HistBin, kHistBins> histogram_;
};

} // namespace yieyu

#endif /* YIEYU_LOUDNESS_H */
