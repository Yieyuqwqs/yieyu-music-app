// ---------------------------------------------------------------------------
// 本地插值升频（Hi-Res）：多相 Blackman 窗 sinc 重采样。
//
// 来源：老项目 `android/sound-effects/.../hires_jni.cpp`（作者自有代码），
//       移植为纯 C++17 内核；接口按本项目约定拆出（hires_abi.h）。
//
// 为什么自己做：
//   系统的 AudioTrack 只做廉价线性插值。把 44.1k 直接标成 192k 输出，
//   结果只是"采样率标签变了"，听感不但没提升，高频还容易镜像折叠。
//   这里用**多相 sinc**把补零插值后的信号真正滤波到新采样率，
//   等效于"先理想插值、再抗镜像低通"。
//
// 结构：
//   1. 化简比例 L/M（如 192000/44100 = 640/147）；
//   2. 预生成 L 个相位的 48 抽头核（sinc × Blackman，每相位归一化到 DC=1）；
//   3. 逐输出样本：按相位取核，对历史 48 点做乘加 —— 每声道 48 次乘加。
//
// 约束：
//   - process 热路径不分配内存（历史缓冲与核表都在 configure 时建好）；
//   - 固定 48 抽头延迟（96k/192k 下分别约 0.5ms/0.25ms，可忽略）。
// ---------------------------------------------------------------------------
#ifndef YIEYU_HIRES_H
#define YIEYU_HIRES_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <utility>
#include <vector>

#include "simd_kernels.h"

namespace yieyu {

class HiresCore {
public:
    static constexpr int kTaps = 48;

    bool configure(int in_rate, int channels, int out_rate) {
        if (channels < 1 || channels > 2) return false;
        if (in_rate < 8000 || in_rate > 384000) return false;
        if (out_rate < 8000 || out_rate > 384000) return false;
        if (out_rate == in_rate) return false;

        int a = in_rate;
        int b = out_rate;
        while (b != 0) {
            const int t = a % b;
            a = b;
            b = t;
        }
        const int g = a > 0 ? a : 1;
        const int m = in_rate / g;    // 下采样因子
        const int l = out_rate / g;   // 上采样因子
        if (l <= 0 || m <= 0) return false;
        // 核表大小上限：极端比例（44.1k → 384k = 1280 相位）也要能建但别爆内存
        if ((long long) l * kTaps > 32768 * 8) return false;

        // 先在本地建好再提交：失败保留旧配置，不留半成品
        std::vector<float> kernel;
        if (!build_kernel(l, in_rate, out_rate, kernel)) return false;
        // 历史环必须容纳整个核跨度：emit 时窗口为 [n0-47, n0]，且条件
        // next_pos+kTaps<=total 保证 n0<=total-48，即最旧样本距最新约
        // 94~95 个样本。原环长 56 会读到已被覆盖的新样本（波形失真）。
        // 128（2 的幂，mask 取模）留 33 样本余量；对齐/延迟不变。
        const int hist_size = 128;
        std::vector<float> hist_l, hist_r;
        try {
            hist_l.assign((size_t) hist_size, 0.0f);
            hist_r.assign((size_t) hist_size, 0.0f);
        } catch (...) {
            return false;
        }
        in_rate_ = in_rate;
        out_rate_ = out_rate;
        channels_ = channels;
        m_ = m;
        l_ = l;
        step_ = (double) m_ / (double) l_;
        kernel_ = std::move(kernel);
        hist_l_ = std::move(hist_l);
        hist_r_ = std::move(hist_r);
        hist_size_ = hist_size;
        clear_state();
        reset_pending_.store(false, std::memory_order_relaxed);
        configured_ = true;
        return true;
    }

    /** 任意线程可调：只置标志，音频线程在下一块 process 开头真正清状态
     * （与 crossfeed/expander 等内核同一做法，避免与 process 并发踩历史环） */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    bool ready() const { return configured_; }
    int in_rate() const { return in_rate_; }
    int out_rate() const { return out_rate_; }
    int channels() const { return channels_; }

    /** 给定输入帧数，输出最多多少帧（调用方按这个分配缓冲） */
    int max_output_frames(int in_frames) const {
        if (!configured_ || in_frames <= 0) return 0;
        const double v = (double) in_frames * (double) l_ / (double) m_ + 8.0;
        // 极大 in_frames 时 double->int 溢出是 UB：钳到 INT_MAX（调用方分配必然失败而非越界）
        if (!(v < (double) std::numeric_limits<int>::max())) return std::numeric_limits<int>::max();
        return (int) v;
    }

    /** 若喂入 in_frames，本块将产生的确切输出帧数（容量校验用） */
    int pending_output_frames(int in_frames) const {
        if (!configured_ || in_frames <= 0) return 0;
        const double final_total = (double) total_ + (double) in_frames;
        if (next_pos_ + (double) kTaps > final_total) return 0;
        const double count = std::floor((final_total - (double) kTaps - next_pos_) / step_ + 1e-6) + 1.0;
        if (!(count < (double) std::numeric_limits<int>::max())) return std::numeric_limits<int>::max();
        return count > 0.0 ? (int) count : 0;
    }
    /** 上一块是否因输出容量不足被整块拒绝（未消费任何输入） */
    bool last_block_rejected() const { return last_rejected_; }
    /** 上一块拒绝时所需的输出容量 */
    int last_needed_frames() const { return last_needed_; }

    /**
     * @param in 交错 PCM16
     * @param in_frames 输入帧数
     * @param out 交错 PCM16 输出缓冲（容量由 max_output_frames 决定）
     * @param out_capacity_frames 输出缓冲可容纳的帧数
     * @return 实际写出的帧数
     */
    int process_i16(const int16_t *in, int in_frames, int16_t *out, int out_capacity_frames) {
        if (!configured_ || in == nullptr || out == nullptr) return 0;
        if (in_frames <= 0 || out_capacity_frames < 0) return 0;
        // 延迟 reset 先落地再算容量：pending 依赖 total_/next_pos_，
        // 用清零前状态算会误拒/误放
        if (reset_pending_.exchange(false, std::memory_order_acq_rel)) clear_state();
        // 容量不足整块拒绝、不消费输入：原先中途 return 会丢弃剩余输入，
        // 且下一块继续写历史会覆盖尚未输出的窗口。调用方查
        // last_block_rejected()/last_needed_frames() 扩容后重喂同一块。
        const int needed = pending_output_frames(in_frames);
        if (needed > out_capacity_frames) {
            last_rejected_ = true;
            last_needed_ = needed;
            return 0;
        }
        last_rejected_ = false;
        last_needed_ = needed;
        int produced = 0;

        for (int f = 0; f < in_frames; ++f) {
            const float l_in = (float) in[f * channels_] / 32768.0f;
            const float r_in = (float) (channels_ == 2 ? in[f * channels_ + 1] : in[f * channels_]) / 32768.0f;
            hist_l_[(size_t) write_] = l_in;
            hist_r_[(size_t) write_] = r_in;
            write_ = (write_ + 1) & (hist_size_ - 1);  // hist_size_ 恒为 2 的幂
            ++total_;

            // 每喂一个样本，只要历史够长就吐输出
            while (next_pos_ + (double) kTaps <= (double) total_) {
                if (produced >= out_capacity_frames) return produced;  // 兜底：正常不会走到
                emit_one(out, produced);
                ++produced;
                next_pos_ += step_;
            }
        }
        return produced;
    }

    /** 诊断：已生成相位数（0 = 没配置好）、累计输出帧数 */
    int phases() const { return (int) (kernel_.size() / kTaps); }
    unsigned long long produced_total() const { return produced_total_; }

private:
    /** 真正清状态：只在 configure 与音频线程 process 开头调用 */
    void clear_state() {
        std::fill(hist_l_.begin(), hist_l_.end(), 0.0f);
        std::fill(hist_r_.begin(), hist_r_.end(), 0.0f);
        write_ = 0;
        total_ = 0;
        // 先攒够 kTaps 个样本再开始输出：保证第一块就有完整的历史窗口
        next_pos_ = (double) kTaps;
        last_rejected_ = false;
        last_needed_ = 0;
    }

    static bool build_kernel(int l, int in_rate, int out_rate, std::vector<float> &kernel) {
        const size_t count = (size_t) l * (size_t) kTaps;
        try {
            kernel.assign(count, 0.0f);
        } catch (...) {
            return false;
        }
        // 降采样抗混叠：核截止须随比例缩放。原核截止在输入奈奎斯特，
        // 96k->48k 时 24k 以上内容直接折叠回带内。cut=min(1,0.92*out/in)：
        // 升采样 cut=1 与原核逐位一致；降采样把过渡带压到输出奈奎斯特以内。
        const double cut = std::min(1.0, 0.92 * (double) out_rate / (double) in_rate);
        // sinc 峰值必须落在窗中心：h[j] = sinc(j + frac - D) × Blackman(j)
        //
        // ⚠️ 曾经写成 sinc(j + frac)（单边半截核）：那是一组"半个 sinc"，
        // 某些相位的直流增益≈0，归一化时被放大两万倍，输出直接爆掉
        // （CI 里"过零 85212、峰值 6084"就是这个错，用 tools/hires-check.mjs 复现并定死的）。
        const double center = (double) (kTaps - 1) / 2.0;
        std::vector<double> tmp;
        try {
            tmp.assign((size_t) kTaps, 0.0);
        } catch (...) {
            return false;
        }
        for (int phase = 0; phase < l; ++phase) {
            const double frac = (double) phase / (double) l;
            double sum = 0.0;
            for (int j = 0; j < kTaps; ++j) {
                const double t = (double) j + frac - center;
                const double ct = cut * t;
                const double sinc = (std::fabs(ct) < 1e-9) ? cut
                                                           : std::sin(M_PI * ct) / (M_PI * t);
                const double w0 = 2.0 * M_PI * (double) j / (double) (kTaps - 1);
                const double window = 0.42 - 0.5 * std::cos(w0) + 0.08 * std::cos(2.0 * w0);
                tmp[(size_t) j] = sinc * window;
                sum += tmp[(size_t) j];
            }
            // 归一化到 DC 增益 1（亮度一致）；sum 太小说明构核出错，宁可不缩放也不放大
            const double inv = (std::fabs(sum) > 0.2) ? (1.0 / sum) : 1.0;
            // 反序存核：emit 时历史窗口按时间升序是连续内存（环形至多两段），
            // 反序核与之同向，点积才能走 NEON 向量载入；正序存则要逐点 gather，
            // 归约型循环编译器又不敢重排，192k 下 48 抽头全是标量乘加。
            for (int j = 0; j < kTaps; ++j) {
                kernel[(size_t) phase * kTaps + (kTaps - 1 - j)] = (float) (tmp[(size_t) j] * inv);
            }
        }

        return true;
    }

    void emit_one(int16_t *out, int frame_index) {
        const long long n0 = (long long) std::floor(next_pos_);
        const double frac = next_pos_ - (double) n0;
        int phase = (int) (frac * (double) l_ + 0.5);
        if (phase >= l_) phase = l_ - 1;
        const float *coeff = &kernel_[(size_t) phase * kTaps];

        float acc_l = 0.0f;
        float acc_r = 0.0f;
        // 历史窗口 [n0-47, n0] 时间升序对应反序核；环形缓冲里至多跨一次
        // 回绕，分两段连续点积（第二段长 0 时 dot2 直接返回），不拷贝不 gather。
        const int start = (int) ((n0 - (kTaps - 1)) & (long long) (hist_size_ - 1));
        const int first = std::min(kTaps, hist_size_ - start);
        simd::dot2(hist_l_.data() + start, hist_r_.data() + start, coeff, first, &acc_l, &acc_r);
        simd::dot2(hist_l_.data(), hist_r_.data(), coeff + first, kTaps - first, &acc_l, &acc_r);

        out[frame_index * channels_] = to_i16(acc_l);
        if (channels_ == 2) out[frame_index * channels_ + 1] = to_i16(acc_r);
        ++produced_total_;
    }

    static int16_t to_i16(float v) {
        if (!(v == v)) v = 0.0f;
        if (v > 1.0f) v = 1.0f;
        if (v < -1.0f) v = -1.0f;
        return (int16_t) std::lrintf(v * 32767.0f);
    }

    int in_rate_ = 0;
    int out_rate_ = 0;
    int channels_ = 2;
    int l_ = 1;
    int m_ = 1;
    double step_ = 1.0;
    bool configured_ = false;

    std::vector<float> kernel_;
    std::vector<float> hist_l_;
    std::vector<float> hist_r_;
    int hist_size_ = 0;
    int write_ = 0;
    long long total_ = 0;
    double next_pos_ = 0.0;
    unsigned long long produced_total_ = 0;
    std::atomic<bool> reset_pending_{false};
    bool last_rejected_ = false;
    int last_needed_ = 0;
};

}  // namespace yieyu

#endif
