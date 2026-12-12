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
//      曾改到 -49（+9dB）：真实房间 IR 实测湿声单独就比干声响 +2~+4dB，
//      再乘房间 wetGain 0.8~2.4 必然软限幅糊成一团，已回老标定。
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
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
#include <utility>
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
    /** 外层块 512 帧、FFT 1024 点（2× 块长，重叠相加）。
     *  老项目是非均匀分区（128/1024/8192 三档）+ 实数 FFT；移植成均匀
     *  256 块 + 全复数谱后，4 秒立体声 IR 实测占桌面单核 35%、手机
     *  音频线程必然欠载爆音。块长翻倍 + 只算半谱（实信号共轭对称）
     *  把 MAC 砍到 1/4；湿声多 11.6ms 预延迟（干声不延迟），
     *  对混响听感是自然的 pre-delay。 */
    static constexpr int kBlock = 512;
    static constexpr int kFft = 1024;
    static constexpr int kBins = kFft / 2 + 1;  // 实信号只需半谱
    static constexpr int kMaxPartitions = 1024;
    // 实时 MAC 预算：flops/s ≈ paths*partitions*kBins*8*rate/kBlock。
    // 预算按手机大核留足余量（同线程还跑整条 DSP 链），超预算截尾
    // 而不是整段拒绝或硬扛到欠载。
    static constexpr long long kFlopBudget = 600000000LL;

    ConvolverCore()
        : acc_l_re_(kFft, 0.0f), acc_l_im_(kFft, 0.0f), acc_r_re_(kFft, 0.0f), acc_r_im_(kFft, 0.0f),
          tail_l_(kBlock, 0.0f), tail_r_(kBlock, 0.0f), in_l_(kBlock, 0.0f), in_r_(kBlock, 0.0f),
          out_l_(kBlock, 0.0f), out_r_(kBlock, 0.0f) {}

    ~ConvolverCore() {
        // 前提：销毁时没有并发 process（与所有 DSP 内核一致）
        delete current_.load(std::memory_order_relaxed);
        for (Kernel *k : retired_) delete k;
    }
    ConvolverCore(const ConvolverCore &) = delete;
    ConvolverCore &operator=(const ConvolverCore &) = delete;

    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000 || channels < 1) return false;
        std::lock_guard<std::mutex> lock(load_mutex_);
        Kernel *old = current_.exchange(nullptr, std::memory_order_seq_cst);
        if (old != nullptr) retired_.push_back(old);
        ready_cached_.store(false, std::memory_order_release);
        partitions_cached_.store(0, std::memory_order_release);
        sample_rate_.store(sample_rate, std::memory_order_release);
        channels_.store(channels > 2 ? 2 : channels, std::memory_order_release);
        reset_pending_.store(true, std::memory_order_release);
        reclaim_retired_locked();
        return true;
    }

    /**
     * 装载脉冲响应（与老项目 PartitionedConvolver / WaveImpulse 对齐）：
     *  1. 接受 1 / 2 / 4 声道，4 声道走真立体声矩阵。
     *  2. IR 采样率与会话不同时先重采样（窗口 sinc，半径 24）。
     *  3. 归一化 -58 dBFS / rms × 44100/rate × (4 声道减半)。
     *  4. 长度上限 4 秒——在拷贝/重采样之前就查，超限直接拒绝。
     *
     * 线程安全（真同步，不再靠 busy 旗标猜）：
     *  新核在本地完整建好后原子交换 current_；旧核进 retired_ 列表，
     *  等音频线程的 hazard 指针不再指向它才回收。装载失败旧 IR 原样保留、
     *  ready() 不变。process 只读 hazard 保护下的核，永不碰半成品。
     *  分区数受 MAC 预算限制（见 kFlopBudget），超预算截尾而非拒绝。
     */
    bool load_ir(const float *ir, int frames, int ir_channels, int ir_sample_rate = 0) {
        if (ir == nullptr || frames <= 0) return false;
        if (ir_channels != 1 && ir_channels != 2 && ir_channels != 4) return false;
        const int sample_rate = sample_rate_.load(std::memory_order_acquire);
        if (sample_rate < 8000) return false;
        const int rate = ir_sample_rate > 0 ? ir_sample_rate : sample_rate;
        if (rate < 8000 || rate > 768000) return false;
        // 时长先查（拷贝/重采样之前）：按 IR 自身采样率与换算后双重把关
        if ((long long) frames > 4LL * (long long) rate) return false;
        const long long est_frames =
            (long long) std::llround((double) frames * (double) sample_rate / (double) rate);
        if (est_frames <= 0 || est_frames > 4LL * (long long) sample_rate + kBlock) return false;

        std::lock_guard<std::mutex> lock(load_mutex_);
        // 锁内复查采样率没被 configure 改掉
        if (sample_rate_.load(std::memory_order_acquire) != sample_rate) return false;

        std::vector<float> work;
        int work_frames = frames;
        if (rate != sample_rate) {
            if (!resample(ir, frames, ir_channels, rate, sample_rate, work, work_frames)) return false;
        } else {
            try {
                work.assign(ir, ir + (size_t) frames * (size_t) ir_channels);
            } catch (...) {
                return false;
            }
        }
        if (work_frames <= 0 || work_frames > sample_rate * 4 + kBlock) return false;
        for (float &v : work) {
            if (!std::isfinite(v)) v = 0.0f;  // 脏样本不进 FFT
        }

        const int tap_count = ir_channels == 4 ? 4 : 2;
        int partitions = (work_frames + kBlock - 1) / kBlock;
        const long long mac_cap = kFlopBudget * kBlock /
            (8LL * kBins * (long long) sample_rate * (long long) tap_count);
        const int partition_cap = (int) std::min<long long>(kMaxPartitions, std::max<long long>(1, mac_cap));
        if (partitions > partition_cap) partitions = partition_cap;  // 截尾保实时
        if (partitions <= 0) return false;
        const int used_frames = std::min(work_frames, partitions * kBlock);

        double power = 0.0;
        const size_t total = (size_t) used_frames * (size_t) ir_channels;
        for (size_t i = 0; i < total; ++i) power += (double) work[i] * (double) work[i];
        double rms = std::sqrt(power / (double) total);
        if (rms < 0.000125) rms = 0.000125;
        /* 电平标定与老项目一致（-58）：房间校准 wetGain 正是按这个
         * 标定配的。-49 时真实房间湿声单独 +2~+4dB（主机实测），
         * 再乘 wetGain 必糊；合成 IR 的 wetGain 也是同口径校准。 */
        const double scale = std::pow(10.0, -58.0 * 0.05) / rms * 44100.0 / (double) sample_rate *
                             (ir_channels == 4 ? 0.5 : 1.0);

        struct Tap { int in_ch; int out_ch; int ir_ch; };
        const Tap taps4[4] = {{0, 0, 0}, {1, 0, 1}, {0, 1, 2}, {1, 1, 3}};
        const Tap taps2a[2] = {{0, 0, 0}, {1, 1, 0}};
        const Tap taps2b[2] = {{0, 0, 0}, {1, 1, 1}};
        const Tap *taps = ir_channels == 4 ? taps4 : (ir_channels == 1 ? taps2a : taps2b);

        Kernel *next = new (std::nothrow) Kernel();
        if (next == nullptr) return false;
        float h_peak = 0.0f;
        try {
            if (!next->fft.init(kFft)) { delete next; return false; }
            next->partitions = partitions;
            next->paths.resize((size_t) tap_count);
            std::vector<float> re((size_t) kFft), im((size_t) kFft);
            for (int t = 0; t < tap_count; ++t) {
                Path &path = next->paths[(size_t) t];
                path.in_ch = taps[t].in_ch;
                path.out_ch = taps[t].out_ch;
                path.h_re.assign((size_t) partitions * kBins, 0.0f);
                path.h_im.assign((size_t) partitions * kBins, 0.0f);
                for (int part = 0; part < partitions; ++part) {
                    const int start = part * kBlock;
                    const int count = std::min(kBlock, used_frames - start);
                    std::fill(re.begin(), re.end(), 0.0f);
                    std::fill(im.begin(), im.end(), 0.0f);
                    for (int i = 0; i < count; ++i) {
                        const size_t src = (size_t) (start + i) * (size_t) ir_channels +
                                           (size_t) taps[t].ir_ch;
                        re[(size_t) i] = (float) ((double) work[src] * scale);
                    }
                    next->fft.forward(re.data(), im.data());
                    std::copy_n(re.begin(), kBins, path.h_re.begin() + (size_t) part * kBins);
                    std::copy_n(im.begin(), kBins, path.h_im.begin() + (size_t) part * kBins);
                    if (part == 0) {
                        for (int k = 0; k < kBins; ++k) {
                            h_peak = std::max(h_peak, std::fabs(re[(size_t) k]));
                        }
                    }
                }
            }
            for (int ch = 0; ch < 2; ++ch) {
                next->x_re[ch].assign((size_t) partitions * kBins, 0.0f);
                next->x_im[ch].assign((size_t) partitions * kBins, 0.0f);
            }
        } catch (...) {
            delete next;  // 失败：旧核未动，ready 不变
            return false;
        }

        Kernel *old = current_.exchange(next, std::memory_order_seq_cst);
        if (old != nullptr) retired_.push_back(old);
        partitions_cached_.store(partitions, std::memory_order_release);
        ready_cached_.store(true, std::memory_order_release);
        dbg_h_peak_.store(h_peak, std::memory_order_relaxed);
        reset_pending_.store(true, std::memory_order_release);  // 新核历史/尾巴从零
        reclaim_retired_locked();
        return true;
    }

    bool ready() const { return ready_cached_.load(std::memory_order_acquire); }

    void set_enabled(int on) { enabled_.store(on != 0 ? 1 : 0, std::memory_order_release); }
    bool enabled() const { return enabled_.load(std::memory_order_acquire) != 0; }

    int partitions() const { return partitions_cached_.load(std::memory_order_acquire); }
    unsigned long long blocks_done() const { return blocks_done_.load(std::memory_order_relaxed); }
    int last_peak() const { return last_peak_.load(std::memory_order_relaxed); }

    /* peak 非有限/极大时先钳制再转 int，避免 (int)NaN/Inf/超范围的 UB */
    static int probe_scale(float v) {
        if (!(v == v)) return 0; /* NaN */
        if (v > 2000.0f) v = 2000.0f;
        if (v < -2000.0f) v = -2000.0f;
        return (int) (v * 1e6f);
    }
    int probe_h() const { return probe_scale(dbg_h_peak_.load(std::memory_order_relaxed)); }
    int probe_x() const { return probe_scale(dbg_x_peak_.load(std::memory_order_relaxed)); }
    int probe_acc() const { return probe_scale(dbg_acc_peak_.load(std::memory_order_relaxed)); }
    int probe_in_first() const { return probe_scale(dbg_in_first_.load(std::memory_order_relaxed)); }
    int probe_frames() const { return dbg_frames_.load(std::memory_order_relaxed); }

    /** 任意线程可调：只置标志，音频线程在下一块 process 开头真正清状态 */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    /** 处理交错 PCM16；未就绪或关闭时逐字节直通（无延迟）。单音频线程调用。 */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0) return 0;
        const int channels = channels_.load(std::memory_order_acquire);
        if (channels < 1) {
            std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            return 0;
        }
        const int frames = sample_count / channels;
        const int tail = sample_count - frames * channels;
        dbg_frames_.store(frames, std::memory_order_relaxed);
        dbg_in_first_.store(std::fabs(to_float(in[0])), std::memory_order_relaxed);

        Kernel *kernel = nullptr;
        if (enabled()) {
            kernel = current_.load(std::memory_order_seq_cst);
            if (kernel != nullptr) {
                hazard_.store(kernel, std::memory_order_seq_cst);
                if (current_.load(std::memory_order_seq_cst) != kernel) {
                    hazard_.store(nullptr, std::memory_order_seq_cst);
                    kernel = nullptr;  // 恰逢换核：这一块出干声，下一块用新核
                }
            }
        }
        if (kernel == nullptr) {
            // reset_pending 不在此消费：留到真正处理时连核历史一起清
            std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }

        if (reset_pending_.exchange(false, std::memory_order_acq_rel)) clear_audio_state(kernel);
        if (hist_pos_ >= kernel->partitions) hist_pos_ = 0;

        for (int f = 0; f < frames; ++f) {
            const float l = to_float(in[(size_t) f * channels]);
            const float r = channels >= 2 ? to_float(in[(size_t) f * channels + 1]) : l;
            in_l_[(size_t) fifo_pos_] = l;
            in_r_[(size_t) fifo_pos_] = r;
            const float produced_l = out_l_[(size_t) fifo_pos_];
            const float produced_r = out_r_[(size_t) fifo_pos_];
            ++fifo_pos_;
            if (fifo_pos_ >= kBlock) {
                fifo_pos_ = 0;
                process_block(*kernel);
            }
            out[(size_t) f * channels] = to_i16(produced_l);
            if (channels >= 2) out[(size_t) f * channels + 1] = to_i16(produced_r);
        }
        if (tail > 0) {  // 非整帧尾巴直通，不混入陈旧湿声
            std::memmove(out + (size_t) frames * channels, in + (size_t) frames * channels,
                         (size_t) tail * sizeof(int16_t));
        }
        hazard_.store(nullptr, std::memory_order_seq_cst);
        return frames;
    }

private:
    struct Path {
        int in_ch = 0;
        int out_ch = 0;
        // 扁平连续存储 [partitions][kBins]：热路径无指针追逐、可向量化，
        // 装载也从上千次小分配变成每路径两次。
        std::vector<float> h_re;
        std::vector<float> h_im;
    };

    /** 一套完整卷积核：装载时建好、交换后不可变（x 历史仅音频线程写） */
    struct Kernel {
        FftRadix2 fft;
        std::vector<Path> paths;
        int partitions = 0;
        std::vector<float> x_re[2];  // [2][partitions][kBins] 扁平
        std::vector<float> x_im[2];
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
        const double out_d = std::round((double) frames / step);
        if (!(out_d >= 8.0) || out_d > 4.0 * (double) to_rate + kBlock) return false;
        const int out_frames = (int) out_d;
        try {
            dst.assign((size_t) out_frames * (size_t) channels, 0.0f);
        } catch (...) {
            return false;
        }
        const int radius = 24;
        // 带限插值：降采样时截止随比例收窄，否则 IR 高频混叠成假反射
        // （老项目 WaveImpulse 有 cutoff，移植时丢了）。
        const double cutoff = std::min(1.0, (double) to_rate / (double) from_rate) * 0.95;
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
                    const double window = 0.5 + 0.5 * std::cos(M_PI * x / (double) radius);
                    const double w = cutoff * sinc(x * cutoff) * window;
                    const float v = src[(size_t) j * (size_t) channels + (size_t) c];
                    acc += (double) (std::isfinite(v) ? v : 0.0f) * w;
                    weight_sum += w;
                }
                dst[(size_t) i * (size_t) channels + (size_t) c] =
                    weight_sum > 1e-9 ? (float) (acc / weight_sum) : 0.0f;
            }
        }
        dst_frames = out_frames;
        return true;
    }

    /** 仅音频线程调用（process 内） */
    void clear_audio_state(Kernel *kernel) {
        if (kernel != nullptr) {
            for (auto &ring : kernel->x_re) std::fill(ring.begin(), ring.end(), 0.0f);
            for (auto &ring : kernel->x_im) std::fill(ring.begin(), ring.end(), 0.0f);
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

    /** load_mutex_ 持有时调用：回收 hazard 不再指向的旧核 */
    void reclaim_retired_locked() {
        Kernel *hazard = hazard_.load(std::memory_order_seq_cst);
        for (size_t i = 0; i < retired_.size();) {
            if (retired_[i] != hazard) {
                delete retired_[i];
                retired_.erase(retired_.begin() + (std::ptrdiff_t) i);
            } else {
                ++i;  // 音频线程还在用，下次装载/configure 再回收
            }
        }
    }

    void process_block(Kernel &kernel) {
        const int partitions = kernel.partitions;
        // 输入谱只存半谱；全谱工作缓冲复用 acc 的后半段镜像补齐
        for (int ch = 0; ch < 2; ++ch) {
            const std::vector<float> &source = ch == 0 ? in_l_ : in_r_;
            std::vector<float> &rex = ch == 0 ? acc_l_re_ : acc_r_re_;
            std::vector<float> &imx = ch == 0 ? acc_l_im_ : acc_r_im_;
            std::fill(rex.begin(), rex.end(), 0.0f);
            std::fill(imx.begin(), imx.end(), 0.0f);
            for (int i = 0; i < kBlock; ++i) rex[(size_t) i] = source[(size_t) i];
            kernel.fft.forward(rex.data(), imx.data());
            float *dst_re = kernel.x_re[ch].data() + (size_t) (hist_pos_ % partitions) * kBins;
            float *dst_im = kernel.x_im[ch].data() + (size_t) (hist_pos_ % partitions) * kBins;
            std::copy_n(rex.begin(), kBins, dst_re);
            std::copy_n(imx.begin(), kBins, dst_im);
            if (ch == 0) {
                float peak = dbg_x_peak_.load(std::memory_order_relaxed);
                for (int k = 0; k < kBins; ++k) peak = std::max(peak, std::fabs(rex[(size_t) k]));
                dbg_x_peak_.store(peak, std::memory_order_relaxed);
            }
        }

        std::fill(acc_l_re_.begin(), acc_l_re_.end(), 0.0f);
        std::fill(acc_l_im_.begin(), acc_l_im_.end(), 0.0f);
        std::fill(acc_r_re_.begin(), acc_r_re_.end(), 0.0f);
        std::fill(acc_r_im_.begin(), acc_r_im_.end(), 0.0f);

        for (const Path &path : kernel.paths) {
            float *__restrict acc_re = (path.out_ch == 0 ? acc_l_re_ : acc_r_re_).data();
            float *__restrict acc_im = (path.out_ch == 0 ? acc_l_im_ : acc_r_im_).data();
            const float *x_re = kernel.x_re[path.in_ch].data();
            const float *x_im = kernel.x_im[path.in_ch].data();
            for (int part = 0; part < partitions; ++part) {
                int idx = hist_pos_ - part;
                while (idx < 0) idx += partitions;
                const float *__restrict xr = x_re + (size_t) idx * kBins;
                const float *__restrict xi = x_im + (size_t) idx * kBins;
                const float *__restrict hr = path.h_re.data() + (size_t) part * kBins;
                const float *__restrict hi = path.h_im.data() + (size_t) part * kBins;
                for (int k = 0; k < kBins; ++k) {
                    acc_re[k] += hr[k] * xr[k] - hi[k] * xi[k];
                    acc_im[k] += hr[k] * xi[k] + hi[k] * xr[k];
                }
            }
        }

        {
            float peak = dbg_acc_peak_.load(std::memory_order_relaxed);
            for (int k = 0; k < kBins; ++k) peak = std::max(peak, std::fabs(acc_l_re_[(size_t) k]));
            dbg_acc_peak_.store(peak, std::memory_order_relaxed);
        }

        // 半谱镜像成共轭全谱再逆变换（实信号的另一半不存也不算）
        for (int ch = 0; ch < 2; ++ch) {
            std::vector<float> &re = ch == 0 ? acc_l_re_ : acc_r_re_;
            std::vector<float> &im = ch == 0 ? acc_l_im_ : acc_r_im_;
            for (int k = 1; k < kFft / 2; ++k) {
                re[(size_t) (kFft - k)] = re[(size_t) k];
                im[(size_t) (kFft - k)] = -im[(size_t) k];
            }
            kernel.fft.inverse(re.data(), im.data());
        }

        float peak = 0.0f;
        for (int i = 0; i < kBlock; ++i) {
            out_l_[(size_t) i] = acc_l_re_[(size_t) i] + tail_l_[(size_t) i];
            out_r_[(size_t) i] = acc_r_re_[(size_t) i] + tail_r_[(size_t) i];
            tail_l_[(size_t) i] = acc_l_re_[(size_t) (i + kBlock)];
            tail_r_[(size_t) i] = acc_r_re_[(size_t) (i + kBlock)];
            peak = std::max(peak, std::max(std::fabs(out_l_[(size_t) i]), std::fabs(out_r_[(size_t) i])));
        }

        hist_pos_ = (hist_pos_ + 1) % partitions;
        blocks_done_.fetch_add(1, std::memory_order_relaxed);
        int lp = (int) (peak * 32767.0f);
        if (lp > 32767) lp = 32767;
        last_peak_.store(lp, std::memory_order_relaxed);
    }

    // ---- 跨线程状态（全部原子；process 单音频线程）----
    std::atomic<Kernel *> current_{nullptr};
    std::atomic<Kernel *> hazard_{nullptr};
    std::atomic<int> sample_rate_{0};
    std::atomic<int> channels_{0};
    std::atomic<int> enabled_{1};
    std::atomic<bool> ready_cached_{false};
    std::atomic<int> partitions_cached_{0};
    std::atomic<bool> reset_pending_{false};
    std::atomic<unsigned long long> blocks_done_{0};
    std::atomic<int> last_peak_{0};
    std::atomic<float> dbg_h_peak_{0.0f};
    std::atomic<float> dbg_x_peak_{0.0f};
    std::atomic<float> dbg_acc_peak_{0.0f};
    std::atomic<float> dbg_in_first_{0.0f};
    std::atomic<int> dbg_frames_{0};

    // ---- 装载侧（load_mutex_ 保护，音频线程永不取这把锁）----
    std::mutex load_mutex_;
    std::vector<Kernel *> retired_;

    // ---- 音频线程独占状态（预分配，热路径零分配）----
    int fifo_pos_ = 0;
    int hist_pos_ = 0;
    std::vector<float> acc_l_re_, acc_l_im_, acc_r_re_, acc_r_im_;
    std::vector<float> tail_l_, tail_r_, in_l_, in_r_, out_l_, out_r_;
};
} // namespace yieyu

#endif
