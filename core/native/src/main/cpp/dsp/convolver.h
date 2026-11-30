// ---------------------------------------------------------------------------
// 分区 FFT 卷积混响内核（纯 C++17，无 JNI 依赖）。
//
// 迁移来源：老项目 `android/sound-effects/.../PartitionedConvolver.java`
//          + `WaveImpulse.java`（作者自有代码，已成品验证）。
//
// 对齐老项目的四件事（上一版缺的正是在这里，详见 AUDIO-PARITY.md）：
//   1. 接受 1 / 2 / 4 声道 IR。4 声道走真立体声矩阵（L→L, L→R, R→L, R→R）；
//      2 声道不再"混成单声道"。
//   2. IR 采样率与会话不同时先重采样（窗口 sinc，半径 24）。
//   3. 归一化用老项目的参考量级：-58 dBFS / rms × 44100/rate × (4 声道减半)。
//      上一版 0.1/rms 实测比老项目响 23 dB。
//   4. 长度上限 4 秒（再长内存与 CPU 都不值得）。
//
// 关键约束：
//   · 关闭时逐字节直通（一个样本都不改，也不产生延迟）
//   · IR 没装载成功时 ready()=false，调用方必须回退算法混响（不假装成功）
//   · 输出钳在 ±1，NaN 兜底；累加用 float，绝不整型溢出
//   · 干湿混合由 ABI 层做（conv_abi.cpp），这样 wet 才真的控制得了混响量
// ---------------------------------------------------------------------------

#ifndef YIEYU_CONVOLVER_H
#define YIEYU_CONVOLVER_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <new>
#include <vector>

namespace yieyu {

class FftRadix2 {
public:
    bool init(int n) {
        if (n < 2 || (n & (n - 1)) != 0) return false;
        n_ = n;
        try {
            cos_.assign((size_t) (n / 2), 0.0f);
            sin_.assign((size_t) (n / 2), 0.0f);
            rev_.assign((size_t) n, 0);
        } catch (...) {
            return false;
        }
        for (int i = 0; i < n / 2; ++i) {
            const double angle = -2.0 * M_PI * (double) i / (double) n;
            cos_[(size_t) i] = (float) std::cos(angle);
            sin_[(size_t) i] = (float) std::sin(angle);
        }
        int bits = 0;
        while ((1 << bits) < n) ++bits;
        for (int i = 0; i < n; ++i) {
            int r = 0;
            for (int b = 0; b < bits; ++b) {
                if (i & (1 << b)) r |= 1 << (bits - 1 - b);
            }
            rev_[(size_t) i] = r;
        }
        return true;
    }

    void forward(float *re, float *im) const {
        transform(re, im, false);
    }

    void inverse(float *re, float *im) const {
        transform(re, im, true);
        const float scale = 1.0f / (float) n_;
        for (int i = 0; i < n_; ++i) {
            re[i] *= scale;
            im[i] *= scale;
        }
    }

private:
    void transform(float *re, float *im, bool invert) const {
        for (int i = 0; i < n_; ++i) {
            const int j = rev_[(size_t) i];
            if (j > i) {
                std::swap(re[i], re[j]);
                std::swap(im[i], im[j]);
            }
        }
        for (int len = 2; len <= n_; len <<= 1) {
            const int half = len / 2;
            const int step = n_ / len;
            for (int i = 0; i < n_; i += len) {
                for (int k = 0; k < half; ++k) {
                    const float wr = cos_[(size_t) (k * step)];
                    const float wi = invert ? -sin_[(size_t) (k * step)] : sin_[(size_t) (k * step)];
                    const int a = i + k;
                    const int b = a + half;
                    const float xr = re[b] * wr - im[b] * wi;
                    const float xi = re[b] * wi + im[b] * wr;
                    re[b] = re[a] - xr;
                    im[b] = im[a] - xi;
                    re[a] += xr;
                    im[a] += xi;
                }
            }
        }
    }

    int n_ = 0;
    std::vector<float> cos_, sin_;
    std::vector<int> rev_;
};

class ConvolverCore {
public:
    /** 外层块 256 帧、FFT 512 点（2× 块长，重叠相加）。44.1k 下多 5.8ms 延迟，听不出 */
    // constexpr（而不是 const）：这两个常量要进构造函数的初始化列表，
    // 走的是"值使用"，C++17 下 constexpr 静态成员自带 inline 定义，不会缺符号。
    static constexpr int kBlock = 256;
    static constexpr int kFft = 512;


    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || channels < 1) return false;
        if (!fft_.init(kFft)) return false;
        sample_rate_ = sample_rate;
        channels_ = channels > 2 ? 2 : channels;
        ready_ = false;
        partitions_ = 0;
        paths_.clear();
        reset();
        return true;
    }

    /**
     * 装载脉冲响应。
     *
     * 与老项目 PartitionedConvolver / WaveImpulse 对齐的四点：
     *  1. 接受 1 / 2 / 4 声道。4 声道按真立体声矩阵卷积（L→L, L→R, R→L, R→R），
     *     不再把双声道"混成单声道"——那是上一版"所有房间一个味"的主因。
     *  2. IR 采样率与会话不同时先重采样（窗口 sinc，半径 24），
     *     否则 48k 的 IR 被当 44.1k 用，房间会小 8.8%、尾巴偏亮。
     *  3. 归一化按老项目的参考量级：-58 dBFS / rms × 44100/rate × (4 声道减半)。
     *     上一版用 0.1/rms，实测比老项目响 23 dB（白噪化、像糊了一层）。
     *  4. 长度上限 4 秒：再长要多好几 MB 内存和一大截 CPU，收益却很小。
     */
    bool load_ir(const float *ir, int frames, int ir_channels, int ir_sample_rate = 0) {
        if (ir == nullptr || frames <= 0) return false;
        if (ir_channels != 1 && ir_channels != 2 && ir_channels != 4) return false;
        if (sample_rate_ < 8000) return false;

        BusyGuard guard(busy_);
        ready_ = false;                     // 装载期间不要用半成品
        const int rate = ir_sample_rate > 0 ? ir_sample_rate : sample_rate_;
        std::vector<float> work;

        int work_frames = frames;
        if (rate != sample_rate_) {
            if (!resample(ir, frames, ir_channels, rate, sample_rate_, work, work_frames)) return false;
        } else {
            try {
                work.assign(ir, ir + (size_t) frames * (size_t) ir_channels);
            } catch (...) {
                return false;
            }
        }
        if (work_frames > sample_rate_ * 4) return false;   // 超过 4 秒不要

        // 归一化：与老项目同一套参考（-58 dBFS × 采样率补偿 × 4 声道减半）
        double power = 0.0;
        const size_t total = (size_t) work_frames * (size_t) ir_channels;
        for (size_t i = 0; i < total; ++i) power += (double) work[i] * (double) work[i];
        double rms = std::sqrt(power / (double) total);
        if (rms < 0.000125) rms = 0.000125;
        const double scale = std::pow(10.0, -58.0 * 0.05) / rms * 44100.0 / (double) sample_rate_ *
                             (ir_channels == 4 ? 0.5 : 1.0);

        const int next_partitions = (work_frames + kBlock - 1) / kBlock;
        if (next_partitions <= 0 || next_partitions > 1024) return false;

        // 路径表：IR 声道 → (输入声道, 输出声道, IR 声道)
        struct Tap {
            int in_ch;
            int out_ch;
            int ir_ch;
        };
        std::vector<Tap> taps;
        if (ir_channels == 1) {
            taps.push_back({0, 0, 0});
            taps.push_back({1, 1, 0});
        } else if (ir_channels == 2) {
            taps.push_back({0, 0, 0});
            taps.push_back({1, 1, 1});
        } else {
            taps.push_back({0, 0, 0});
            taps.push_back({1, 0, 1});
            taps.push_back({0, 1, 2});
            taps.push_back({1, 1, 3});
        }

        try {
            std::vector<Path> next_paths;
            next_paths.resize(taps.size());
            for (size_t t = 0; t < taps.size(); ++t) {
                Path &path = next_paths[t];
                path.in_ch = taps[t].in_ch;
                path.out_ch = taps[t].out_ch;
                path.h_re.assign((size_t) next_partitions, std::vector<float>((size_t) kFft, 0.0f));
                path.h_im.assign((size_t) next_partitions, std::vector<float>((size_t) kFft, 0.0f));
                for (int p = 0; p < next_partitions; ++p) {
                    const int start = p * kBlock;
                    const int count = std::min(kBlock, work_frames - start);
                    std::vector<float> re((size_t) kFft, 0.0f);
                    std::vector<float> im((size_t) kFft, 0.0f);
                    for (int i = 0; i < count; ++i) {
                        const size_t src = (size_t) (start + i) * (size_t) ir_channels +
                                           (size_t) taps[t].ir_ch;
                        re[(size_t) i] = (float) ((double) work[src] * scale);
                    }
                    fft_.forward(re.data(), im.data());
                    path.h_re[(size_t) p] = std::move(re);
                    path.h_im[(size_t) p] = std::move(im);
                    if (p == 0) {
                        for (int k = 0; k < kFft; ++k) {
                            const float v = std::fabs(path.h_re[0][(size_t) k]);
                            if (v > dbg_h_peak_) dbg_h_peak_ = v;
                        }
                    }
                }
            }
            x_re_.assign(2, std::vector<std::vector<float>>());
            x_im_.assign(2, std::vector<std::vector<float>>());
            for (int ch = 0; ch < 2; ++ch) {
                x_re_[(size_t) ch].assign((size_t) next_partitions,
                                          std::vector<float>((size_t) kFft, 0.0f));
                x_im_[(size_t) ch].assign((size_t) next_partitions,
                                          std::vector<float>((size_t) kFft, 0.0f));
            }
            paths_ = std::move(next_paths);
        } catch (...) {
            ready_ = false;
            return false;
        }

        partitions_ = next_partitions;
        reset();
        ready_ = true;
        return true;
    }

    bool ready() const { return ready_; }

    void set_enabled(int on) { enabled_.store(on != 0 ? 1 : 0); }
    bool enabled() const { return enabled_.load() != 0; }

    int partitions() const { return partitions_; }
    unsigned long long blocks_done() const { return blocks_done_; }
    int last_peak() const { return last_peak_; }

    int probe_h() const { return (int) (dbg_h_peak_ * 1e6f); }
    int probe_x() const { return (int) (dbg_x_peak_ * 1e6f); }
    int probe_acc() const { return (int) (dbg_acc_peak_ * 1e6f); }
    int probe_in_first() const { return (int) (dbg_in_first_ * 1e6f); }
    int probe_frames() const { return dbg_frames_; }

    void reset() {
        for (auto &ring : x_re_) {
            for (auto &slot : ring) std::fill(slot.begin(), slot.end(), 0.0f);
        }
        for (auto &ring : x_im_) {
            for (auto &slot : ring) std::fill(slot.begin(), slot.end(), 0.0f);
        }
        std::fill(acc_l_re_.begin(), acc_l_re_.end(), 0.0f);
        std::fill(acc_l_im_.begin(), acc_l_im_.end(), 0.0f);
        std::fill(acc_r_re_.begin(), acc_r_re_.end(), 0.0f);
        std::fill(acc_r_im_.begin(), acc_r_im_.end(), 0.0f);
        std::fill(tail_l_.begin(), tail_l_.end(), 0.0f);
        std::fill(tail_r_.begin(), tail_r_.end(), 0.0f);
        std::fill(in_l_.begin(), in_l_.end(), 0.0f);
        std::fill(in_r_.begin(), in_r_.end(), 0.0f);
        std::fill(out_l_.begin(), out_l_.end(), 0.0f);
        std::fill(out_r_.begin(), out_r_.end(), 0.0f);
        fifo_pos_ = 0;
        hist_pos_ = 0;
    }

    /** 处理交错 PCM16；未就绪或关闭时逐字节直通（无延迟） */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0) return 0;
        const int frames = sample_count / channels_;
        dbg_frames_ = frames;
        dbg_in_first_ = std::fabs(to_float(in[0]));
        if (busy_.load(std::memory_order_acquire) != 0) {
            // 正在装载新 IR：这一块先出干声，绝不碰半成品状态
            std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }
        if (!ready_ || !enabled() || partitions_ <= 0 || paths_.empty()) {
            std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }


        for (int f = 0; f < frames; ++f) {
            const float l = to_float(in[(size_t) f * channels_]);
            const float r = channels_ >= 2 ? to_float(in[(size_t) f * channels_ + 1]) : l;
            in_l_[(size_t) fifo_pos_] = l;
            in_r_[(size_t) fifo_pos_] = r;
            const float produced_l = out_l_[(size_t) fifo_pos_];
            const float produced_r = out_r_[(size_t) fifo_pos_];
            ++fifo_pos_;
            if (fifo_pos_ >= kBlock) {
                fifo_pos_ = 0;
                process_block();
            }
            out[(size_t) f * channels_] = to_i16(produced_l);
            if (channels_ >= 2) out[(size_t) f * channels_ + 1] = to_i16(produced_r);
        }
        return frames;
    }

private:
    /**
     * 装载中：音频线程必须直通。
     *
     * 真实事故：换房间时在 UI 线程 load_ir 重建全部 kernel/history 向量，
     * 而音频线程正在 process_i16 里读同一批向量 —— 轻则一声爆响/噪声，
     * 重则读到已释放内存。用一把"装载中"的旗标把这只手挡住：
     * 装载期间音频线程只做 memcpy（干声），装完再恢复处理。
     */
    struct BusyGuard {
        std::atomic<int> &flag;
        explicit BusyGuard(std::atomic<int> &f) : flag(f) { flag.store(1); }
        ~BusyGuard() { flag.store(0); }
    };

    struct Path {

        int in_ch = 0;
        int out_ch = 0;
        std::vector<std::vector<float>> h_re;
        std::vector<std::vector<float>> h_im;
    };

    static float to_float(int16_t v) { return (float) v / 32768.0f; }
    static int16_t to_i16(float v) {
        if (!(v == v)) v = 0.0f;
        if (v > 1.0f) v = 1.0f;
        if (v < -1.0f) v = -1.0f;
        return (int16_t) lrintf(v * 32767.0f);
    }

    static double sinc(double x) {
        if (std::fabs(x) < 1e-9) return 1.0;
        const double px = M_PI * x;
        return std::sin(px) / px;
    }

    /** IR 重采样（窗口 sinc，半径 24）：与老项目 WaveImpulse 的做法一致 */
    static bool resample(const float *src, int frames, int channels, int from_rate, int to_rate,
                         std::vector<float> &dst, int &dst_frames) {
        const double step = (double) from_rate / (double) to_rate;
        const int out_frames = (int) std::lround((double) frames / step);
        if (out_frames < 8) return false;
        try {
            dst.assign((size_t) out_frames * (size_t) channels, 0.0f);
        } catch (...) {
            return false;
        }
        const int radius = 24;
        for (int i = 0; i < out_frames; ++i) {
            const double center = (double) i * step;
            const int base = (int) std::floor(center);
            for (int c = 0; c < channels; ++c) {
                double acc = 0.0;
                double weight_sum = 0.0;
                for (int k = -radius; k <= radius; ++k) {
                    const int j = base + k;
                    if (j < 0 || j >= frames) continue;
                    const double x = center - (double) j;
                    const double window = 0.5 + 0.5 * std::cos(M_PI * (double) k / (double) (radius + 1));
                    const double w = sinc(x) * window;
                    acc += (double) src[(size_t) j * (size_t) channels + (size_t) c] * w;
                    weight_sum += w;
                }
                dst[(size_t) i * (size_t) channels + (size_t) c] =
                    weight_sum > 1e-9 ? (float) (acc / weight_sum) : 0.0f;
            }
        }
        dst_frames = out_frames;
        return true;
    }

    void process_block() {
        // 1) 两个输入声道各做一次 FFT，塞进各自的历史环
        for (int ch = 0; ch < 2; ++ch) {
            const std::vector<float> &source = ch == 0 ? in_l_ : in_r_;
            const int slot = hist_pos_ % partitions_;
            std::vector<float> &rex = x_re_[(size_t) ch][(size_t) slot];
            std::vector<float> &imx = x_im_[(size_t) ch][(size_t) slot];
            std::fill(rex.begin(), rex.end(), 0.0f);
            std::fill(imx.begin(), imx.end(), 0.0f);
            for (int i = 0; i < kBlock; ++i) rex[(size_t) i] = source[(size_t) i];
            fft_.forward(rex.data(), imx.data());
            if (ch == 0) {
                for (int k = 0; k < kFft; ++k) {
                    const float v = std::fabs(rex[(size_t) k]);
                    if (v > dbg_x_peak_) dbg_x_peak_ = v;
                }
            }
        }

        // 2) 每条路径：Σ H[p] · X[当前 - p]，累加进对应输出声道的频域缓冲
        std::fill(acc_l_re_.begin(), acc_l_re_.end(), 0.0f);
        std::fill(acc_l_im_.begin(), acc_l_im_.end(), 0.0f);
        std::fill(acc_r_re_.begin(), acc_r_re_.end(), 0.0f);
        std::fill(acc_r_im_.begin(), acc_r_im_.end(), 0.0f);

        for (const Path &path : paths_) {
            std::vector<float> &acc_re = path.out_ch == 0 ? acc_l_re_ : acc_r_re_;
            std::vector<float> &acc_im = path.out_ch == 0 ? acc_l_im_ : acc_r_im_;
            for (int p = 0; p < partitions_; ++p) {
                int idx = hist_pos_ - p;
                while (idx < 0) idx += partitions_;
                const std::vector<float> &xr = x_re_[(size_t) path.in_ch][(size_t) idx];
                const std::vector<float> &xi = x_im_[(size_t) path.in_ch][(size_t) idx];
                const std::vector<float> &hr = path.h_re[(size_t) p];
                const std::vector<float> &hi = path.h_im[(size_t) p];
                for (int k = 0; k < kFft; ++k) {
                    acc_re[(size_t) k] += hr[(size_t) k] * xr[(size_t) k] - hi[(size_t) k] * xi[(size_t) k];
                    acc_im[(size_t) k] += hr[(size_t) k] * xi[(size_t) k] + hi[(size_t) k] * xr[(size_t) k];
                }
            }
        }

        for (int k = 0; k < kFft; ++k) {
            const float v = std::fabs(acc_l_re_[(size_t) k]);
            if (v > dbg_acc_peak_) dbg_acc_peak_ = v;
        }

        // 3) 回到时域，重叠相加（左右各一次）
        fft_.inverse(acc_l_re_.data(), acc_l_im_.data());
        fft_.inverse(acc_r_re_.data(), acc_r_im_.data());

        float peak = 0.0f;
        for (int i = 0; i < kBlock; ++i) {
            out_l_[(size_t) i] = acc_l_re_[(size_t) i] + tail_l_[(size_t) i];
            out_r_[(size_t) i] = acc_r_re_[(size_t) i] + tail_r_[(size_t) i];
            tail_l_[(size_t) i] = acc_l_re_[(size_t) (i + kBlock)];
            tail_r_[(size_t) i] = acc_r_re_[(size_t) (i + kBlock)];
            const float al = std::fabs(out_l_[(size_t) i]);
            const float ar = std::fabs(out_r_[(size_t) i]);
            if (al > peak) peak = al;
            if (ar > peak) peak = ar;
        }

        hist_pos_ = (hist_pos_ + 1) % partitions_;
        blocks_done_ += 1;
        last_peak_ = (int) (peak * 32767.0f);
        if (last_peak_ > 32767) last_peak_ = 32767;
    }

    int sample_rate_ = 0;
    int channels_ = 0;
    int partitions_ = 0;
    bool ready_ = false;
    int fifo_pos_ = 0;
    int hist_pos_ = 0;
    unsigned long long blocks_done_ = 0;
    int last_peak_ = 0;
    float dbg_h_peak_ = 0.0f;
    float dbg_x_peak_ = 0.0f;
    float dbg_acc_peak_ = 0.0f;
    float dbg_in_first_ = 0.0f;
    int dbg_frames_ = 0;
    std::atomic<int> busy_{0};

    FftRadix2 fft_;

    std::vector<std::vector<std::vector<float>>> x_re_;   // [2][partitions][kFft]
    std::vector<std::vector<std::vector<float>>> x_im_;
    std::vector<Path> paths_;
    std::vector<float> acc_l_re_, acc_l_im_, acc_r_re_, acc_r_im_;
    std::vector<float> tail_l_, tail_r_, in_l_, in_r_, out_l_, out_r_;
    std::atomic<int> enabled_{1};

public:
    ConvolverCore()
        : acc_l_re_(kFft, 0.0f), acc_l_im_(kFft, 0.0f), acc_r_re_(kFft, 0.0f), acc_r_im_(kFft, 0.0f),
          tail_l_(kBlock, 0.0f), tail_r_(kBlock, 0.0f), in_l_(kBlock, 0.0f), in_r_(kBlock, 0.0f),
          out_l_(kBlock, 0.0f), out_r_(kBlock, 0.0f) {}
};
} // namespace yieyu

#endif
