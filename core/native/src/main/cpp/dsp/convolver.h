// 分区 FFT 卷积混响内核（纯 C++17，无 JNI 依赖）。
//
// 迁移来源：老项目的 PartitionedConvolver.java（167 行，依赖 jTransforms）。
// 这里不照抄它的三档分区（128/1024/8192），改成**均匀分区**：
//   · 均匀分区的代码短一半，出错面小；档位优化是后续的性能工作，不是正确性问题
//   · 块 256 帧、FFT 1024 点，44.1k 下延迟 5.8ms，听不出来
//
// 关键约束：
//   · 关闭时逐字节直通（一个样本都不改，也不产生延迟）
//   · IR 没加载成功时 ready()=false，调用方必须回退（不装成功）
//   · 卷积核按 IR 的 RMS 归一化，避免不同 IR 音量差十倍
//   · 输出钳在 ±1，NaN 兜底；累加用 float，绝不整型溢出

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

/** 迭代式 radix-2 复数 FFT（正变换 + 逆变换，逆变换自带 1/N） */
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
    /** 块大小 256 帧、FFT 1024 点（2× 块长，重叠相加） */
    static const int kBlock = 256;
    static const int kFft = 1024;

    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 192000) return false;
        if (channels < 1 || channels > 8) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        if (!fft_.init(kFft)) return false;
        try {
            in_re_.assign((size_t) kFft, 0.0f);
            in_im_.assign((size_t) kFft, 0.0f);
            acc_re_.assign((size_t) kFft, 0.0f);
            acc_im_.assign((size_t) kFft, 0.0f);
            tail_.assign((size_t) kBlock, 0.0f);
            in_fifo_.assign((size_t) kBlock, 0.0f);
            out_fifo_.assign((size_t) kBlock, 0.0f);
        } catch (...) {
            return false;
        }
        reset();
        return true;
    }

    /**
     * 装载脉冲响应（交错或单声道浮点）。
     * @param ir 数据；@param frames 每声道帧数；@param ir_channels 1 或 2
     * @return 成功与否（失败时 ready() 保持 false，调用方必须回退）
     */
    bool load_ir(const float *ir, int frames, int ir_channels) {
        if (ir == nullptr || frames <= 0 || (ir_channels != 1 && ir_channels != 2)) return false;
        if (sample_rate_ <= 0) return false;

        // 按 RMS 归一化：不同 IR 的绝对音量差很多，不归一化会让"换个房间音量突变"
        double power = 0.0;
        for (int i = 0; i < frames * ir_channels; ++i) {
            power += (double) ir[i] * (double) ir[i];
        }
        const double rms = std::sqrt(power / (double) (frames * ir_channels));
        // 目标：卷积后整体响度接近原声（经验值 -20dBFS 参考，配合 wet 混合使用）
        const double scale = rms > 1e-9 ? (0.1 / rms) : 1.0;

        partitions_ = (frames + kBlock - 1) / kBlock;
        if (partitions_ <= 0) return false;
        // 上限保护：1M 帧（23 秒）已经远超任何房间 IR
        if (partitions_ > 4096) return false;

        try {
            h_re_.assign((size_t) partitions_, std::vector<float>());
            h_im_.assign((size_t) partitions_, std::vector<float>());
            x_re_.assign((size_t) partitions_, std::vector<float>());
            x_im_.assign((size_t) partitions_, std::vector<float>());
            for (int p = 0; p < partitions_; ++p) {
                h_re_[(size_t) p].assign((size_t) kFft, 0.0f);
                h_im_[(size_t) p].assign((size_t) kFft, 0.0f);
                x_re_[(size_t) p].assign((size_t) kFft, 0.0f);
                x_im_[(size_t) p].assign((size_t) kFft, 0.0f);
            }
        } catch (...) {
            ready_ = false;
            return false;
        }

        // 每个分区：取 IR 的一段，补零到 kFft，做 FFT
        for (int p = 0; p < partitions_; ++p) {
            std::fill(h_re_[(size_t) p].begin(), h_re_[(size_t) p].end(), 0.0f);
            std::fill(h_im_[(size_t) p].begin(), h_im_[(size_t) p].end(), 0.0f);
            const int start = p * kBlock;
            const int count = std::min(kBlock, frames - start);
            for (int i = 0; i < count; ++i) {
                const int idx = start + i;
                // 双声道 IR 混成单声道再卷积：双耳声像交给环绕模块去做，
                // 这里只负责"房间感"，避免两个空间模块互相打架
                const float value = ir_channels == 1
                                        ? ir[idx]
                                        : 0.5f * (ir[idx * 2] + ir[idx * 2 + 1]);
                h_re_[(size_t) p][(size_t) i] = (float) (value * scale);
            }
            fft_.forward(h_re_[(size_t) p].data(), h_im_[(size_t) p].data());
            if (p == 0) {
                for (int k = 0; k < kFft; ++k) {
                    const float v = std::fabs(h_re_[(size_t) p][(size_t) k]);
                    if (v > dbg_h_peak_) dbg_h_peak_ = v;
                }
            }
        }


        reset();
        ready_ = true;
        return true;
    }

    bool ready() const { return ready_; }

    /**
     * 诊断探针（定标 1e6，避免整数化把小值抹成 0）：
     *   h   = IR 频域最大幅值（0 → IR 没进 FFT）
     *   x   = 输入块频域最大幅值（0 → 输入没进来）
     *   acc = 累加后频域最大幅值（0 → 乘法结果被抹平）
     */
    int probe_h() const { return (int) (dbg_h_peak_ * 1e6f); }
    int probe_x() const { return (int) (dbg_x_peak_ * 1e6f); }
    int probe_acc() const { return (int) (dbg_acc_peak_ * 1e6f); }
    /** 卷积真正收到的第一个样本绝对值（0 → 进来的就是静音） */
    int probe_in_first() const { return (int) (dbg_in_first_ * 1e6f); }
    /** 最近一次算出的帧数（0 → 通道数或 sample_count 有问题） */
    int probe_frames() const { return dbg_frames_; }


    /** 诊断：分区数 / 已处理块数 / 最近一块湿声峰值（0~32767） */
    int partitions() const { return partitions_; }

    unsigned long long blocks_done() const { return blocks_done_; }
    int last_peak() const { return last_peak_; }

    void set_enabled(int on) { enabled_.store(on != 0 ? 1 : 0); }
    bool enabled() const { return enabled_.load() != 0; }

    void reset() {
        std::fill(in_fifo_.begin(), in_fifo_.end(), 0.0f);
        std::fill(out_fifo_.begin(), out_fifo_.end(), 0.0f);
        std::fill(tail_.begin(), tail_.end(), 0.0f);
        std::fill(acc_re_.begin(), acc_re_.end(), 0.0f);
        std::fill(acc_im_.begin(), acc_im_.end(), 0.0f);
        for (size_t p = 0; p < x_re_.size(); ++p) {
            std::fill(x_re_[p].begin(), x_re_[p].end(), 0.0f);
            std::fill(x_im_[p].begin(), x_im_[p].end(), 0.0f);
        }
        fifo_pos_ = 0;
        hist_pos_ = 0;
    }

    /** 处理交错 PCM16；未就绪或关闭时逐字节直通（无延迟） */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0) return 0;
        const int frames = sample_count / channels_;
        // 探针：记录"卷积到底收到了什么"，用于区分"没喂进来"和"喂进来但算成 0"
        dbg_frames_ = frames;
        dbg_in_first_ = std::fabs(to_float(in[0]));
        if (!ready_ || !enabled() || channels_ < 1 || partitions_ <= 0) {

            std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
            return frames;
        }

        for (int f = 0; f < frames; ++f) {
            // 单声道输入（或用左右平均）驱动卷积
            float mono = 0.0f;
            for (int c = 0; c < channels_; ++c) mono += to_float(in[f * channels_ + c]);
            mono /= (float) channels_;

            in_fifo_[(size_t) fifo_pos_] = mono;
            const float produced = out_fifo_[(size_t) fifo_pos_];
            ++fifo_pos_;
            if (fifo_pos_ >= kBlock) {
                fifo_pos_ = 0;
                process_block();
            }

            // 只输出"卷积后的湿声"：干湿混合由 ABI 层做，
            // 这样 wet 参数才真的控制得了混响量（否则拖滑块没反应）。
            for (int c = 0; c < channels_; ++c) {
                out[f * channels_ + c] = to_i16(produced);
            }

        }
        return frames;
    }

private:
    static float to_float(int16_t v) { return (float) v / 32768.0f; }
    static int16_t to_i16(float v) {
        if (!(v == v)) v = 0.0f;
        if (v > 1.0f) v = 1.0f;
        if (v < -1.0f) v = -1.0f;
        return (int16_t) lrintf(v * 32767.0f);
    }

    void process_block() {
        // 1) 当前输入块 → 频域，放进历史环
        std::fill(in_re_.begin(), in_re_.end(), 0.0f);
        std::fill(in_im_.begin(), in_im_.end(), 0.0f);
        for (int i = 0; i < kBlock; ++i) in_re_[(size_t) i] = in_fifo_[(size_t) i];
        fft_.forward(in_re_.data(), in_im_.data());
        for (int k = 0; k < kFft; ++k) {
            const float v = std::fabs(in_re_[(size_t) k]);
            if (v > dbg_x_peak_) dbg_x_peak_ = v;
        }
        const int slot = hist_pos_ % partitions_;

        std::copy(in_re_.begin(), in_re_.end(), x_re_[(size_t) slot].begin());
        std::copy(in_im_.begin(), in_im_.end(), x_im_[(size_t) slot].begin());

        // 2) 频域累加：Σ H[p] · X[当前 - p]
        std::fill(acc_re_.begin(), acc_re_.end(), 0.0f);
        std::fill(acc_im_.begin(), acc_im_.end(), 0.0f);
        for (int p = 0; p < partitions_; ++p) {
            int idx = hist_pos_ - p;
            while (idx < 0) idx += partitions_;
            const std::vector<float> &xr = x_re_[(size_t) idx];
            const std::vector<float> &xi = x_im_[(size_t) idx];
            const std::vector<float> &hr = h_re_[(size_t) p];
            const std::vector<float> &hi = h_im_[(size_t) p];
            for (int k = 0; k < kFft; ++k) {
                acc_re_[(size_t) k] += hr[(size_t) k] * xr[(size_t) k] - hi[(size_t) k] * xi[(size_t) k];
                acc_im_[(size_t) k] += hr[(size_t) k] * xi[(size_t) k] + hi[(size_t) k] * xr[(size_t) k];
            }
        }

        // 探针：累加后（逆变换前）频域最大幅值
        for (int k = 0; k < kFft; ++k) {
            const float v = std::fabs(acc_re_[(size_t) k]);
            if (v > dbg_acc_peak_) dbg_acc_peak_ = v;
        }

        // 3) 回到时域，重叠相加
        fft_.inverse(acc_re_.data(), acc_im_.data());

        for (int i = 0; i < kBlock; ++i) {
            out_fifo_[(size_t) i] = acc_re_[(size_t) i] + tail_[(size_t) i];
        }
        for (int i = 0; i < kBlock; ++i) {
            tail_[(size_t) i] = acc_re_[(size_t) (i + kBlock)];
        }
        hist_pos_ = (hist_pos_ + 1) % partitions_;

        // 诊断用：记录处理的块数与最近一块的湿声峰值。
        // 有了这两个数，真机上就能区分"没跑"和"跑了但输出是 0"。
        blocks_done_ += 1;
        float peak = 0.0f;
        for (int i = 0; i < kBlock; ++i) {
            const float v = out_fifo_[(size_t) i] < 0.0f ? -out_fifo_[(size_t) i] : out_fifo_[(size_t) i];
            if (v > peak) peak = v;
        }
        last_peak_ = (int) (peak * 32767.0f);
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




    FftRadix2 fft_;
    std::vector<std::vector<float>> h_re_, h_im_, x_re_, x_im_;
    std::vector<float> in_re_, in_im_, acc_re_, acc_im_, tail_, in_fifo_, out_fifo_;
    std::atomic<int> enabled_{1};
};

} // namespace yieyu

#endif // YIEYU_CONVOLVER_H
