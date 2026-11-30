// ---------------------------------------------------------------------------
// 假无损鉴别器（纯 C++17，无 JNI、无 Android 依赖）
//
// 干什么：听歌时顺手统计这首歌**高频到哪儿为止**，判断"标称无损"是不是转码货。
// 为什么值得做：320k 的 mp3 转成 flac 后，文件是无损的，但 16k 以上其实一片死寂；
// 平台标"无损"不代表当年录制/发行时没被压过。
//
// 三条工程约束（违反任何一条都会让结果不可信或拖垮播放）：
//
// ① 音频线程只做 memcpy
//    feed() 只做下混 + 写环形缓冲，**不做 FFT**。FFT 由 drain() 在分析线程做
//    （沿用 audio_session 定下的规矩：音频回调越短越安全）。
//
// ② 统计是"整首累计"，不是"某一瞬间"
//    逐帧把功率谱累加起来：安静段不会拉低整体，副歌也不会让某一段偏亮；
//    结果还带"看了多少秒"，样本不够就如实说"不够"，不给结论。
//
// ③ 只说"大概率"
//    老录音本身高频就少（1950 年代的母带 12k 以上几乎没内容）。
//    所以输出的是"截止频率 + 置信度 + 档位"，不是判决书。
// ---------------------------------------------------------------------------

#ifndef YIEYU_LOSSLESS_PROBE_H
#define YIEYU_LOSSLESS_PROBE_H

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace yieyu {

/** 判决档位：只说大概率，不给断言 */
enum LosslessVerdict {
    kLosslessUnknown = 0, /* 样本不够 / 太安静 / 无法判断 */
    kLosslessTrue = 1,    /* 截止 ≥ 19.5k：大概率真无损 */
    kLossless320 = 2,     /* 16k ~ 19.5k：约 320k 转码 */
    kLosslessMid = 3,     /* 14.5k ~ 16k：约 192~256k */
    kLosslessLow = 4,     /* < 14.5k：128k 或更低 */
};

/** 一次分析的结果（都是"到目前为止"的统计） */
struct LosslessReport {
    double cutoff_hz;   /* 高频截止点；0 = 判不出来 */
    double level_db;    /* 高频残余相对 1~4kHz 的电平（越小说明切得越干净） */
    double confidence;  /* 0..1：数据量 + 跌落陡峭度 + 高频残余 */
    int verdict;        /* LosslessVerdict */
    int frames;         /* 已累计的 FFT 帧数 */
    double seconds;     /* 已统计秒数（按输入样本数估） */
};

/**
 * 累加式分析器。
 *
 * 生命周期：一首歌一个实例（切歌就 reset）。
 * 线程：feed() 允许在音频线程调用；drain() / report() 只在分析线程调用。
 */
class LosslessProbe {
public:
    LosslessProbe(int sample_rate, int channels, int fft_size = 4096)
        : rate_(sample_rate > 0 ? sample_rate : 48000),
          channels_(channels > 0 ? channels : 2),
          fft_size_(normalize_fft(fft_size)),
          bins_(fft_size_ / 2 + 1),
          ring_(static_cast<size_t>(rate_) * 2), /* 2 秒缓冲：够分析线程一次一口气追上 */
          power_(static_cast<size_t>(bins_), 0.0),
          re_(static_cast<size_t>(fft_size_), 0.0f),
          im_(static_cast<size_t>(fft_size_), 0.0f) {
        /* 汉宁窗：矩形窗的频谱泄漏会把 16k 的"墙"糊成一团斜坡，判不准 */
        window_.resize(static_cast<size_t>(fft_size_));
        for (int i = 0; i < fft_size_; ++i) {
            window_[static_cast<size_t>(i)] =
                    0.5f - 0.5f * cosf(2.0f * 3.14159265358979323846f * (float) i / (float) (fft_size_ - 1));
        }
    }

    void reset() {
        std::fill(power_.begin(), power_.end(), 0.0);
        frames_ = 0;
        samples_seen_ = 0;
        write_ = 0;
        read_ = 0;
        filled_ = 0;
    }

    /** 音频线程：下混成单声道并写入环形缓冲（不做 FFT、不分配） */
    void feed(const int16_t *pcm, int sample_count, int channels) {
        if (pcm == nullptr || sample_count <= 0) return;
        const int ch = channels > 0 ? channels : channels_;
        const int frames = sample_count / ch;
        if (frames <= 0) return;
        for (int frame = 0; frame < frames; ++frame) {
            float sum = 0.0f;
            for (int c = 0; c < ch; ++c) {
                sum += (float) pcm[(size_t) frame * (size_t) ch + (size_t) c] * (1.0f / 32768.0f);
            }
            push_mono(sum / (float) ch);
        }
    }

    /** 分析线程：从环形缓冲取帧、做 FFT、累加功率谱。返回本次吃掉的帧数 */
    int drain(int max_frames = 64) {
        int done = 0;
        while (done < max_frames && available() >= fft_size_) {
            for (int i = 0; i < fft_size_; ++i) {
                re_[static_cast<size_t>(i)] = pop_mono() * window_[static_cast<size_t>(i)];
                im_[static_cast<size_t>(i)] = 0.0f;
            }
            fft(re_, im_);
            for (int bin = 0; bin < bins_; ++bin) {
                const double re = re_[static_cast<size_t>(bin)];
                const double im = im_[static_cast<size_t>(bin)];
                power_[static_cast<size_t>(bin)] += re * re + im * im;
            }
            frames_ += 1;
            done += 1;
        }
        return done;
    }

    /** 已经累计的秒数 */
    double seconds() const {
        return (double) samples_seen_ / (double) rate_;
    }

    /**
     * 出结论。
     *
     * 判定逻辑（2026-12-01 重写：CI #451 三条仪器测试全红之后）：
     * 1. 每个 bin 取 3 bin 平均，抑制单根正弦的窗泄漏尖峰；
     * 2. 以**全曲峰值**为 0dB（不再用"1~4kHz 中位数"当分母——
     *    稀疏谱上那段可能是空的，中位数塌到 1e-30 会把泄漏算成满电平）；
     * 3. 从 20kHz 往下扫，找第一个"比峰值高不过 55dB 衰减"的 bin，
     *    它就是高频到顶的位置；
     * 4. 用这个位置分档；置信度 = 数据量 × 墙以上残留有多干净。
     *
     * 只看"相对峰值"的好处：整首歌录得小 12dB 不会影响结论，
     * 静音段、单音、正弦梳也不会把参考电平打穿。
     */
    LosslessReport report() const {
        LosslessReport out{};
        out.frames = frames_;
        out.seconds = seconds();
        out.verdict = kLosslessUnknown;
        if (frames_ < 4) return out; /* 少于 4 帧（约 0.4 秒）不下结论 */

        const double nyquist = (double) rate_ / 2.0;
        const double bin_hz = (double) rate_ / (double) fft_size_;
        const int scan_hi = bin_of(std::min(nyquist * 0.98, 21000.0), bin_hz, bins_);
        const int scan_lo = bin_of(8000.0, bin_hz, bins_);
        if (scan_hi <= scan_lo) return out;

        auto smooth_power = [this](int bin) {
            const int lo = std::max(0, bin - 1);
            const int hi = std::min(bins_ - 1, bin + 1);
            double sum = 0.0;
            for (int b = lo; b <= hi; ++b) sum += power_[static_cast<size_t>(b)];
            return sum / (double) (hi - lo + 1);
        };

        double peak_power = 0.0;
        const int peak_lo = bin_of(200.0, bin_hz, bins_);
        for (int bin = peak_lo; bin < bins_; ++bin) {
            peak_power = std::max(peak_power, smooth_power(bin));
        }
        if (peak_power <= 0.0) return out; /* 全程安静（或纯直流），判不了 */

        /* 找墙：从高往低，最高的"比峰值高不过 55dB 衰减"的 bin */
        double cutoff = 0.0;
        for (int bin = scan_hi; bin >= scan_lo; --bin) {
            const double db = 10.0 * log10((smooth_power(bin) + 1e-30) / (peak_power + 1e-30));
            if (db > -55.0) {
                cutoff = (double) bin * bin_hz;
                break;
            }
        }
        out.cutoff_hz = cutoff;
        if (cutoff <= 0.0) return out; /* 8k 以上全空：可能是纯低频素材，也可能没数据，不给结论 */

        /* 墙以上残留（相对峰值）：切得越干净，越可能是编码截断而不是素材本身没高频 */
        double residual_db = -200.0;
        const int residual_from = bin_of(cutoff, bin_hz, bins_);
        for (int bin = residual_from; bin <= scan_hi; ++bin) {
            const double db = 10.0 * log10((smooth_power(bin) + 1e-30) / (peak_power + 1e-30));
            residual_db = std::max(residual_db, db);
        }
        const bool reaches_top = cutoff >= 19500.0;
        if (reaches_top) residual_db = 0.0;
        out.level_db = residual_db;

        /* 分档（只看截止频率，档位文字一律带"大概率"） */
        if (reaches_top) out.verdict = kLosslessTrue;
        else if (cutoff >= 16000.0) out.verdict = kLossless320;
        else if (cutoff >= 14500.0) out.verdict = kLosslessMid;
        else out.verdict = kLosslessLow;

        /* 置信度 = 数据量 × 切得干净的程度。
           残留 -40dB 及以上更像素材本身高频少（老录音），只给 0.35 的底；
           越接近 -70dB 越像硬截断，给满。 */
        const double seconds_factor = std::min(1.0, seconds() / 10.0);
        const double clean_factor = reaches_top ? 1.0
                                               : std::min(1.0, std::max(0.0, (-40.0 - residual_db) / 30.0));
        out.confidence = seconds_factor * (0.35 + 0.65 * clean_factor);
        return out;
    }

private:
    static int normalize_fft(int size) {
        int n = 1024;
        while (n < size && n < 16384) n <<= 1;
        return n;
    }

    static int bin_of(double hz, double bin_hz, int bins) {
        if (bin_hz <= 0.0) return 0;
        int bin = (int) (hz / bin_hz + 0.5);
        if (bin < 0) bin = 0;
        if (bin >= bins) bin = bins - 1;
        return bin;
    }

    void push_mono(float value) {
        ring_[write_] = value;
        write_ = (write_ + 1) % ring_.size();
        if (filled_ < ring_.size()) filled_ += 1;
        samples_seen_ += 1;
    }

    float pop_mono() {
        const float value = ring_[read_];
        read_ = (read_ + 1) % ring_.size();
        if (filled_ > 0) filled_ -= 1;
        return value;
    }

    size_t available() const { return filled_; }

    /** 迭代式 radix-2 FFT（原地，长度须为 2 的幂） */
    static void fft(std::vector<float> &re, std::vector<float> &im) {
        const int n = (int) re.size();
        for (int i = 1, j = 0; i < n; ++i) {
            int bit = n >> 1;
            for (; j & bit; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                std::swap(re[(size_t) i], re[(size_t) j]);
                std::swap(im[(size_t) i], im[(size_t) j]);
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            const float angle = -2.0f * 3.14159265358979323846f / (float) len;
            const float wr = cosf(angle);
            const float wi = sinf(angle);
            for (int i = 0; i < n; i += len) {
                float cur_r = 1.0f;
                float cur_i = 0.0f;
                for (int k = 0; k < len / 2; ++k) {
                    const int a = i + k;
                    const int b = i + k + len / 2;
                    const float ur = re[(size_t) a];
                    const float ui = im[(size_t) a];
                    const float vr = re[(size_t) b] * cur_r - im[(size_t) b] * cur_i;
                    const float vi = re[(size_t) b] * cur_i + im[(size_t) b] * cur_r;
                    re[(size_t) a] = ur + vr;
                    im[(size_t) a] = ui + vi;
                    re[(size_t) b] = ur - vr;
                    im[(size_t) b] = ui - vi;
                    const float next_r = cur_r * wr - cur_i * wi;
                    cur_i = cur_r * wi + cur_i * wr;
                    cur_r = next_r;
                }
            }
        }
    }

    int rate_;
    int channels_;
    int fft_size_;
    int bins_;
    std::vector<float> ring_;
    size_t write_ = 0;
    size_t read_ = 0;
    size_t filled_ = 0;
    std::vector<double> power_;
    std::vector<float> window_;
    std::vector<float> re_;
    std::vector<float> im_;
    long long frames_ = 0;
    long long samples_seen_ = 0;
};

}  // namespace yieyu

#endif  // YIEYU_LOSSLESS_PROBE_H
