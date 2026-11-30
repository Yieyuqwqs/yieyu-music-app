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
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace yieyu {

class HiresCore {
public:
    static const int kTaps = 48;

    bool configure(int in_rate, int channels, int out_rate) {
        if (channels < 1 || channels > 2) return false;
        if (in_rate < 8000 || in_rate > 384000) return false;
        if (out_rate < 8000 || out_rate > 384000) return false;
        if (out_rate == in_rate) return false;

        in_rate_ = in_rate;
        out_rate_ = out_rate;
        channels_ = channels;

        int a = in_rate;
        int b = out_rate;
        while (b != 0) {
            const int t = a % b;
            a = b;
            b = t;
        }
        const int g = a > 0 ? a : 1;
        m_ = in_rate / g;    // 下采样因子
        l_ = out_rate / g;   // 上采样因子
        if (l_ <= 0 || m_ <= 0) return false;
        // 核表大小上限：极端比例（44.1k → 384k = 1280 相位）也要能建但别爆内存
        if ((long long) l_ * kTaps > 32768 * 8) return false;
        step_ = (double) m_ / (double) l_;

        if (!build_kernel()) return false;

        hist_size_ = kTaps + 8;
        try {
            hist_l_.assign((size_t) hist_size_, 0.0f);
            hist_r_.assign((size_t) hist_size_, 0.0f);
        } catch (...) {
            return false;
        }
        reset();
        configured_ = true;
        return true;
    }

    void reset() {
        std::fill(hist_l_.begin(), hist_l_.end(), 0.0f);
        std::fill(hist_r_.begin(), hist_r_.end(), 0.0f);
        write_ = 0;
        total_ = 0;
        // 先攒够 kTaps 个样本再开始输出：保证第一块就有完整的历史窗口
        next_pos_ = (double) kTaps;
    }

    bool ready() const { return configured_; }
    int in_rate() const { return in_rate_; }
    int out_rate() const { return out_rate_; }
    int channels() const { return channels_; }

    /** 给定输入帧数，输出最多多少帧（调用方按这个分配缓冲） */
    int max_output_frames(int in_frames) const {
        if (!configured_ || in_frames <= 0) return 0;
        return (int) ((double) in_frames * (double) l_ / (double) m_) + 8;
    }

    /**
     * @param in 交错 PCM16
     * @param in_frames 输入帧数
     * @param out 交错 PCM16 输出缓冲（容量由 max_output_frames 决定）
     * @param out_capacity_frames 输出缓冲可容纳的帧数
     * @return 实际写出的帧数
     */
    int process_i16(const int16_t *in, int in_frames, int16_t *out, int out_capacity_frames) {
        if (!configured_ || in == nullptr || out == nullptr) return 0;
        if (in_frames <= 0 || out_capacity_frames <= 0) return 0;
        int produced = 0;

        for (int f = 0; f < in_frames; ++f) {
            const float l_in = (float) in[f * channels_] / 32768.0f;
            const float r_in = (float) (channels_ == 2 ? in[f * channels_ + 1] : in[f * channels_]) / 32768.0f;
            hist_l_[(size_t) write_] = l_in;
            hist_r_[(size_t) write_] = r_in;
            write_ = (write_ + 1 == hist_size_) ? 0 : write_ + 1;
            ++total_;

            // 每喂一个样本，只要历史够长就吐输出
            while (next_pos_ + (double) kTaps <= (double) total_) {
                if (produced >= out_capacity_frames) return produced;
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
    bool build_kernel() {
        const size_t count = (size_t) l_ * (size_t) kTaps;
        try {
            kernel_.assign(count, 0.0f);
        } catch (...) {
            return false;
        }
        // sinc 峰值必须落在窗中心：h[j] = sinc(j + frac - D) × Blackman(j)
        //
        // ⚠️ 曾经写成 sinc(j + frac)（单边半截核）：那是一组"半个 sinc"，
        // 某些相位的直流增益≈0，归一化时被放大两万倍，输出直接爆掉
        // （CI 里"过零 85212、峰值 6084"就是这个错，用 tools/hires-check.mjs 复现并定死的）。
        const double center = (double) (kTaps - 1) / 2.0;
        std::vector<double> tmp((size_t) kTaps, 0.0);
        for (int phase = 0; phase < l_; ++phase) {
            const double frac = (double) phase / (double) l_;
            double sum = 0.0;
            for (int j = 0; j < kTaps; ++j) {
                const double t = (double) j + frac - center;
                const double sinc = (std::fabs(t) < 1e-9) ? 1.0 : std::sin(M_PI * t) / (M_PI * t);
                const double w0 = 2.0 * M_PI * (double) j / (double) (kTaps - 1);
                const double window = 0.42 - 0.5 * std::cos(w0) + 0.08 * std::cos(2.0 * w0);
                tmp[(size_t) j] = sinc * window;
                sum += tmp[(size_t) j];
            }
            // 归一化到 DC 增益 1（亮度一致）；sum 太小说明构核出错，宁可不缩放也不放大
            const double inv = (std::fabs(sum) > 0.2) ? (1.0 / sum) : 1.0;
            for (int j = 0; j < kTaps; ++j) {
                kernel_[(size_t) phase * kTaps + j] = (float) (tmp[(size_t) j] * inv);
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
        // 环形缓冲直接递减取下标，热路径里不做取模（48 次取模在 192k 下很贵）
        int slot = (int) (n0 % (long long) hist_size_);
        for (int j = 0; j < kTaps; ++j) {
            acc_l += hist_l_[(size_t) slot] * coeff[j];
            acc_r += hist_r_[(size_t) slot] * coeff[j];
            slot = (slot == 0) ? hist_size_ - 1 : slot - 1;
        }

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
};

}  // namespace yieyu

#endif
