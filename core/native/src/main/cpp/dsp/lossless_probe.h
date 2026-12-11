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
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <thread>
#include <utility>
#include <vector>

namespace yieyu {

/** 判决档位：只说大概率，不给断言 */
enum LosslessVerdict {
    kLosslessUnknown = 0, /* 样本不够 / 太安静 / 无法判断 */
    kLosslessTrue = 1,    /* 截止 ≥ 19.5k：大概率真无损 */
    kLossless320 = 2,     /* 16k ~ 19.5k：约 320k 转码 */
    kLosslessMid = 3,     /* 14.5k ~ 16k：约 192~256k */
    kLosslessLow = 4,     /* 13k 以下：128k 或更低 */
    kLosslessSoft = 5,    /* 有高频台阶但跌落不深：像素材本身就没高频（老录音/母带），不下结论 */
};

/** 一次分析的结果（都是"到目前为止"的统计） */
struct LosslessReport {
    double cutoff_hz;   /* 高频边缘；0 = 判不出来 */
    double drop_db;     /* 边缘两侧的跌落深度（dB）：硬截断通常 >60，自然衰减 <40 */
    double confidence;  /* 0..1：= score / 100 */
    int verdict;        /* LosslessVerdict */
    int score;          /* 0..100 置信分（档位 + 边缘稳定性 + 跌落深度 + 数据量） */
    int hard_edge;      /* 1 = 硬截断（drop >= 60dB），0 = 自然衰减 */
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
        : rate_(sample_rate < 8000 ? 8000 : (sample_rate > 768000 ? 768000 : sample_rate)),
          channels_(channels < 1 ? 1 : (channels > 8 ? 8 : channels)),
          fft_size_(normalize_fft(fft_size)),
          bins_(fft_size_ / 2 + 1),
          ring_capacity_(ring_capacity_for(rate_)),
          ring_mask_(ring_capacity_ - 1),
          ring_(new std::atomic<float>[ring_capacity_]),
          power_(static_cast<size_t>(bins_), 0.0),
          re_(static_cast<size_t>(fft_size_), 0.0f),
          im_(static_cast<size_t>(fft_size_), 0.0f) {
        for (size_t i = 0; i < ring_capacity_; ++i) ring_[i].store(0.0f, std::memory_order_relaxed);
        for (int i = 0; i < kChunks; ++i) {
            chunk_power_[i].assign(static_cast<size_t>(bins_), 0.0);
            chunk_frames_[i] = 0;
        }
        /* 汉宁窗：矩形窗的频谱泄漏会把 16k 的"墙"糊成一团斜坡，判不准 */
        window_.resize(static_cast<size_t>(fft_size_));
        for (int i = 0; i < fft_size_; ++i) {
            window_[static_cast<size_t>(i)] =
                    0.5f - 0.5f * cosf(2.0f * 3.14159265358979323846f * (float) i / (float) (fft_size_ - 1));
        }
    }

    /**
     * 安全重置协议：置 resetting_ 后新的 feed/drain 直接放弃，
     * 等在飞的操作排空再清状态。任意线程可调（切歌时 UI 线程调），
     * 不得在 feed/drain 内部调用。
     */
    void reset() {
        resetting_.store(true, std::memory_order_seq_cst);
        while (active_ops_.load(std::memory_order_seq_cst) != 0) std::this_thread::yield();
        std::fill(power_.begin(), power_.end(), 0.0);
        for (int i = 0; i < kChunks; ++i) {
            std::fill(chunk_power_[i].begin(), chunk_power_[i].end(), 0.0);
            chunk_frames_[i] = 0;
        }
        frames_ = 0;
        last_segment_ = -1;
        write_seq_.store(0, std::memory_order_relaxed);
        read_seq_.store(0, std::memory_order_relaxed);
        samples_seen_.store(0, std::memory_order_relaxed);
        dropped_.store(0, std::memory_order_relaxed);
        resetting_.store(false, std::memory_order_seq_cst);
    }

    /** 音频线程：下混成单声道并写入环形缓冲（不做 FFT、不分配）。单生产者。 */
    void feed(const int16_t *pcm, int sample_count, int channels) {
        if (pcm == nullptr || sample_count <= 0) return;
        if (!enter_op()) return;
        const int ch = channels > 0 ? (channels > 64 ? 64 : channels) : channels_;
        const int frames = sample_count / ch;
        for (int frame = 0; frame < frames; ++frame) {
            float sum = 0.0f;
            for (int c = 0; c < ch; ++c) {
                sum += (float) pcm[(size_t) frame * (size_t) ch + (size_t) c] * (1.0f / 32768.0f);
            }
            push_mono(sum / (float) ch);
        }
        leave_op();
    }

    /**
     * 分析线程：从环形缓冲取帧、做 FFT、累加功率谱。返回本次吃掉的帧数。单消费者。
     * 拷贝后用 CAS 认领读序号：若期间生产者因溢出推进了 read（丢弃最旧），
     * CAS 失败，本帧拷贝可能混入覆盖样本，整帧丢弃重试，绝不累加脏谱。
     */
    int drain(int max_frames = 64) {
        if (max_frames <= 0) return 0;
        if (!enter_op()) return 0;
        int done = 0;
        while (done < max_frames) {
            const uint64_t read = read_seq_.load(std::memory_order_acquire);
            const uint64_t write = write_seq_.load(std::memory_order_acquire);
            if (write - read < (uint64_t) fft_size_) break;
            for (int i = 0; i < fft_size_; ++i) {
                re_[static_cast<size_t>(i)] =
                    ring_[(size_t) ((read + (uint64_t) i) & ring_mask_)].load(std::memory_order_relaxed) *
                    window_[static_cast<size_t>(i)];
                im_[static_cast<size_t>(i)] = 0.0f;
            }
            uint64_t expected = read;
            if (!read_seq_.compare_exchange_strong(expected, read + (uint64_t) fft_size_,
                                                   std::memory_order_acq_rel)) {
                continue;  // 被溢出推进抢先：丢弃本帧拷贝
            }
            fft(re_, im_);
            // 按时间分段（每段约 3 秒），不是按帧号交织：一致性才反映时间稳定性。
            // 段号轮转复用 chunk 时先清掉旧段的累计。
            const long long segment = frames_ / frames_per_chunk();
            const int chunk = (int) (segment % kChunks);
            if (segment != last_segment_) {
                std::fill(chunk_power_[chunk].begin(), chunk_power_[chunk].end(), 0.0);
                chunk_frames_[chunk] = 0;
                last_segment_ = segment;
            }
            for (int bin = 0; bin < bins_; ++bin) {
                const double re = re_[static_cast<size_t>(bin)];
                const double im = im_[static_cast<size_t>(bin)];
                const double add = re * re + im * im;
                power_[static_cast<size_t>(bin)] += add;
                chunk_power_[chunk][static_cast<size_t>(bin)] += add;
            }
            chunk_frames_[chunk] += 1;
            frames_ += 1;
            done += 1;
        }
        leave_op();
        return done;
    }

    /** 溢出丢弃的样本数（分析线程追不上时丢最旧，不覆盖未读造假谱） */
    unsigned long long dropped_samples() const {
        return (unsigned long long) dropped_.load(std::memory_order_relaxed);
    }

    /**
     * 槽位映射（唯一一份）。
     *
     * 为什么集中在这里：ABI 和播放会话两条路径都要把结论搬给 Kotlin，
     * 各写一份 6~8 行赋值，改字段时漏一处就是"界面显示 A、播放链路显示 B"。
     * 顺序与 YIEYU_LOSSLESS_SLOTS 一致：
     *   [0] cutoff  [1] drop  [2] confidence  [3] verdict  [4] frames
     *   [5] seconds [6] score [7] hard_edge
     */
    static constexpr int kSlots = 8;

    void fill_slots(double *out, int capacity) const {
        if (out == nullptr || capacity <= 0) return;
        const LosslessReport value = report();
        const double slots[kSlots] = {
            value.cutoff_hz,
            value.drop_db,
            value.confidence,
            (double) value.verdict,
            (double) value.frames,
            value.seconds,
            (double) value.score,
            (double) value.hard_edge,
        };
        const int count = capacity < kSlots ? capacity : kSlots;
        for (int i = 0; i < count; ++i) out[i] = slots[i];
    }

    /** 已经累计的秒数 */
    double seconds() const {
        const uint64_t seen = samples_seen_.load(std::memory_order_relaxed);
        const uint64_t dropped = dropped_.load(std::memory_order_relaxed);
        const uint64_t kept = seen > dropped ? seen - dropped : 0;
        return (double) kept / (double) rate_;
    }

    /**
     * 出结论（2026-12-01 自研第二版：峰值保持带谱 + 跌落深度 + 分段一致性）。
     *
     * 为什么要重写：旧版只找"第一个高于阈值的 bin"。它只在"谱很密"时成立，
     * 遇到稀疏谱（正弦梳、电子乐长音）要么误判、要么被窗泄漏带偏，
     * 而且只给档位不给"有多确定"，用户看到 320k 也不知道该不该信。
     *
     * 四步（全部纯数学，不依赖任何第三方库）：
     *
     * ① 峰值保持带谱：8k..21k 按 1/12 倍频程分带，**每带取带内最大 bin**。
     *    为什么取最大值而不是平均：音乐谱是分音梳，带内平均会被缺口拉低一半以上；
     *    最大值跟着分音走，带与带之间可比。
     *
     * ② 边缘：平台电平取 1~6kHz 各带最大值（内容最满处的电平），
     *    判据 = 平台 - 25dB；从高频往低频扫，第一个"整带都低于判据"的带，
     *    它的**下沿**就是高频边缘。硬截断时这个边缘误差 < 1/12 倍频程。
     *
     * ③ 跌落深度 drop = 平台 - 顶端三带中位数。
     *    ≥ 60dB = 硬截断（编码器把整段频带清零，墙上墙下差 90dB 量级）；
     *    < 40dB = 自然衰减（老录音/母带本来就窄）。
     *    这一条是"真无损 vs 转码"的关键判据：只看到"高频少"不等于被压过。
     *
     * ④ 置信分 0..100：跌落深度 45% + 分段一致性 35% + 数据量 20%。
     *    分段一致性 = 把 12 秒切 4 段各求一次边缘，标准差越小越稳；
     *    一两次瞬态噪声骗不过它。
     *
     * 档位：
     *   edge ≥ 19.5k → 真无损（内容铺到顶上，没有墙）
     *   否则 drop ≥ 60dB → 320k / 中档 / 低档（按 edge 分）
     *   否则 → 自然衰减（不下结论，别把老母带冤枉成转码）
     */
    LosslessReport report() const {
        if (!enter_op()) {
            LosslessReport out{};
            out.verdict = kLosslessUnknown;
            return out;
        }
        const LosslessReport value = report_locked();
        leave_op();
        return value;
    }

private:
    LosslessReport report_locked() const {
        LosslessReport out{};
        out.frames = (int) frames_;
        out.seconds = seconds();
        out.verdict = kLosslessUnknown;
        if (frames_ < 4) return out; /* 少于 4 帧（约 0.4 秒）不下结论 */
        /* rate<=32k 奈奎斯特<=16k，顶带必然"截止"，无法区分转码与采样率本身 */
        if (rate_ <= 32000) return out;

        const Profile profile = profile_of(power_.data());
        if (!profile.valid) return out;

        out.cutoff_hz = (double) profile.edge_hz;
        out.drop_db = profile.drop_db;
        out.hard_edge = profile.drop_db >= kHardDropDb ? 1 : 0;

        const double consistency = chunk_consistency();
        const double data_factor = std::min(1.0, seconds() / 10.0);
        const double drop_factor = std::min(1.0, std::max(0.0, (profile.drop_db - 20.0) / 60.0));

        if (profile.edge_hz >= kEdgeTrueHz) {
            out.verdict = kLosslessTrue;
            out.score = score_of(0.45 + 0.35 * consistency + 0.20 * data_factor);
        } else if (out.hard_edge == 0) {
            out.verdict = kLosslessSoft;
            out.score = score_of(0.20 + 0.30 * consistency + 0.10 * data_factor);
        } else {
            if (profile.edge_hz >= kEdge320Hz) out.verdict = kLossless320;
            else if (profile.edge_hz >= kEdgeMidHz) out.verdict = kLosslessMid;
            else out.verdict = kLosslessLow;
            out.score = score_of(0.45 * drop_factor + 0.35 * consistency + 0.20 * data_factor);
        }
        out.confidence = (double) out.score / 100.0;
        return out;
    }

private:
    /* ---- 判决常量（改这里必须同步 tools/probe-sim.mjs，规则 37 会查）---- */
    static constexpr int kPerOctave = 12;      /* 1/12 倍频程分带 */
    static constexpr double kBandLoHz = 8000.0;
    static constexpr double kBandHiHz = 21000.0;
    static constexpr double kPlateauLoHz = 1000.0;
    static constexpr double kPlateauHiHz = 6000.0;
    static constexpr double kDropRefDb = 25.0; /* 判据 = 平台 - 25dB */
    static constexpr double kHardDropDb = 60.0;
    static constexpr double kEdgeTrueHz = 19500.0;
    static constexpr double kEdge320Hz = 15800.0;
    static constexpr double kEdgeMidHz = 13000.0;

    struct Profile {
        int edge_hz = 0;
        double drop_db = 0.0;
        bool valid = false;
    };

    static int score_of(double value) {
        if (value <= 0.0) return 0;
        if (value >= 1.0) return 100;
        return (int) (value * 100.0 + 0.5);
    }

    /* 1/12 倍频程带：返回 [下沿Hz, 带内最大功率] 序列 */
    struct Band {
        double lo_hz;
        double power;
    };

    static std::vector<Band> bands_of(const double *power, int bins, double bin_hz,
                                      double lo_hz, double hi_hz) {
        std::vector<Band> bands;
        const double ratio = std::pow(2.0, 1.0 / (double) kPerOctave);
        for (double f = lo_hz; f < hi_hz; f *= ratio) {
            const int lo = bin_of(f, bin_hz, bins);
            const int hi = bin_of(f * ratio, bin_hz, bins);
            double peak = 0.0;
            for (int b = lo; b <= hi && b < bins; ++b) peak = std::max(peak, power[b]);
            bands.push_back({f, peak});
        }
        return bands;
    }

    Profile profile_of(const double *power) const {
        Profile out;
        const double bin_hz = (double) rate_ / (double) fft_size_;
        double peak = 0.0;
        const int from = bin_of(200.0, bin_hz, bins_);
        for (int b = from; b < bins_; ++b) peak = std::max(peak, power[b]);
        if (peak <= 0.0) return out;
        const auto db = [peak](double value) {
            return 10.0 * std::log10((value + 1e-30) / (peak + 1e-30));
        };

        const std::vector<Band> reference = bands_of(power, bins_, bin_hz, kPlateauLoHz, kPlateauHiHz);
        if (reference.empty()) return out;
        double plateau = -1.0e9;
        for (const Band &band : reference) plateau = std::max(plateau, db(band.power));
        const double level = plateau - kDropRefDb;

        const double top_hz = std::min(kBandHiHz, (double) rate_ * 0.5 * 0.98);
        const std::vector<Band> scan = bands_of(power, bins_, bin_hz, kBandLoHz, top_hz);
        if (scan.empty()) return out;

        /* 从高频往低频：整带都低于判据 → 内容在这带下沿就停了 */
        int edge = 0;
        for (int i = (int) scan.size() - 1; i >= 0; --i) {
            if (db(scan[(size_t) i].power) < level) {
                edge = (int) scan[(size_t) i].lo_hz;
                continue;
            }
            break;
        }

        std::vector<double> top;
        for (int i = std::max(0, (int) scan.size() - 3); i < (int) scan.size(); ++i) {
            top.push_back(db(scan[(size_t) i].power));
        }
        std::sort(top.begin(), top.end());
        const double floor_db = top.empty() ? -200.0 : top[top.size() / 2];
        /* 最高频带仍达标（edge 保持 0）：内容铺到顶，是真无损信号而非判不出来 */
        if (edge == 0) edge = (int) top_hz;
        out.edge_hz = edge;
        out.drop_db = plateau - floor_db;
        out.valid = edge > 0;
        return out;
    }

    /** 分段一致性：4 段各求边缘，标准差越小越稳（1 = 完全一致） */
    double chunk_consistency() const {
        std::vector<double> edges;
        for (int c = 0; c < kChunks; ++c) {
            if (chunk_frames_[c] < 4) continue;
            const Profile profile = profile_of(chunk_power_[c].data());
            if (profile.valid) edges.push_back((double) profile.edge_hz);
        }
        if (edges.size() < 2) return 1.0;
        double sum = 0.0;
        for (double value : edges) sum += value;
        const double mean = sum / (double) edges.size();
        double variance = 0.0;
        for (double value : edges) variance += (value - mean) * (value - mean);
        const double sd = std::sqrt(variance / (double) edges.size());
        const double result = 1.0 - sd / 800.0;
        return std::min(1.0, std::max(0.0, result));
    }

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

    static size_t ring_capacity_for(int rate) {
        size_t cap = 16384;
        while (cap < (size_t) rate * 2) cap <<= 1;  // 约 2 秒，2 的幂用 mask
        return cap;
    }

    long long frames_per_chunk() const {
        const long long v = (long long) rate_ * 3 / (long long) fft_size_;
        return v < 1 ? 1 : v;
    }

    bool enter_op() const {
        active_ops_.fetch_add(1, std::memory_order_seq_cst);
        if (resetting_.load(std::memory_order_seq_cst)) {
            active_ops_.fetch_sub(1, std::memory_order_seq_cst);
            return false;
        }
        return true;
    }
    void leave_op() const { active_ops_.fetch_sub(1, std::memory_order_seq_cst); }

    /** 单生产者：满时 CAS 推进 read 丢最旧并计 dropped，绝不静默覆盖未读 */
    void push_mono(float value) {
        const uint64_t write = write_seq_.load(std::memory_order_relaxed);
        for (;;) {
            const uint64_t read = read_seq_.load(std::memory_order_acquire);
            if (write - read < (uint64_t) ring_capacity_) break;
            uint64_t expected = read;
            if (read_seq_.compare_exchange_weak(expected, read + 1, std::memory_order_acq_rel)) {
                dropped_.fetch_add(1, std::memory_order_relaxed);
                break;
            }
            // CAS 失败说明消费者刚认领了一帧，重新检查容量
        }
        ring_[(size_t) (write & ring_mask_)].store(value, std::memory_order_relaxed);
        write_seq_.store(write + 1, std::memory_order_release);
        samples_seen_.fetch_add(1, std::memory_order_relaxed);
    }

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
    size_t ring_capacity_;
    size_t ring_mask_;
    std::unique_ptr<std::atomic<float>[]> ring_;
    // SPSC 单调序号：生产者写 write_seq_，消费者 CAS 认领 read_seq_，
    // 生产者溢出时也可 CAS 推进 read_seq_（丢最旧）。
    std::atomic<uint64_t> write_seq_{0};
    std::atomic<uint64_t> read_seq_{0};
    std::atomic<uint64_t> samples_seen_{0};
    std::atomic<uint64_t> dropped_{0};
    mutable std::atomic<bool> resetting_{false};
    mutable std::atomic<int> active_ops_{0};
    std::vector<double> power_;
    std::vector<float> window_;
    std::vector<float> re_;
    std::vector<float> im_;
    long long frames_ = 0;        // 分析线程独占（report 须与 drain 同线程或停喂后调用）
    long long last_segment_ = -1;

    /* 分段累计：切 4 段各自算边缘，"边缘稳不稳"进置信分 */
    static constexpr int kChunks = 4;
    std::vector<double> chunk_power_[kChunks];
    int chunk_frames_[kChunks] = {0, 0, 0, 0};
};

}  // namespace yieyu

#endif  // YIEYU_LOSSLESS_PROBE_H
