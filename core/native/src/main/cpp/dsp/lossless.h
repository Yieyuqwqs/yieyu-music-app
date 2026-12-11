// ---------------------------------------------------------------------------
// 假无损检测内核（纯 C++17，无 JNI 依赖）。
//
// 重新立项实现，算法依据 AUDIO-CORE.md 第八节记录的四层证据（旧链已删，
// 本文件不照搬旧的「入队 + 分析线程 drain」结构）：
//
//   ① 峰值保持带谱：1~6kHz 平台带 + 8k~21.4kHz 边缘带，均为 1/12 倍频程，
//      每带取带内最大 bin（音乐谱是分音梳，带内平均会被缺口拉低）；
//   ② 边缘：平台 = 1~6kHz 各带最大值，判据 = 平台 -25dB；边缘 = 最高一个
//      仍在判据之上的边缘带的上沿（顶带例外，取其下沿 20159Hz 保守估计，
//      因为它上面没有带能证明内容到此为止）。误差 < 1/12 倍频程；
//   ③ 跌落深度：drop = 平台 - 顶端三带中位数。≥60dB = 硬截断（编码器把
//      整段频带清零），<40dB = 自然衰减（老母带），40~60 灰区如实判不了。
//      这一条才是「真无损 vs 转码」的分界，光看高频少会冤枉老录音；
//   ④ 置信分 0~100：跌落/顶端证据 45% + 分段一致性 35% + 数据量 20%。
//      分段 = 最近 12 秒切 4 段（每段 3 秒，环形复用）各求一次边缘，
//      标准差越小越稳；一两次瞬态骗不过它。
//
// 线程模型（与旧链的根本区别）：
//   - feed() 在音频线程调用，只做累积：攒满一帧（8192 点、50% 重叠）就地
//     FFT 并把带峰值并入峰值保持带谱。全部缓冲预分配，热路径零分配、
//     零锁；带谱是单写者（音频线程）原子量，report() 只读。
//   - report() 在非音频线程调用，只读带谱快照做判决，永不碰音频缓冲。
//     快照用 version 序号防撕裂：feed 更新带谱前后各递增一次（奇=更新中），
//     report 读到前后序号不一致就重试（有界，失败用最后一次读数）。
//   - reset() 任意线程可调，只置标志；音频线程在下一块 feed 开头真正清
//     状态。reset 后、下一块 feed 前 report() 如实返回未知/0 秒。
//   - 立体声逐声道 FFT、带峰值取两声道最大，而不是先下混单声道：
//     反相高频下混会抵消成「没高频」，逐声道取最大没有这个盲区。
//     代价是每 4096 帧两次 8192 点 FFT，远低于 1% CPU。
//
// FFT 复用 convolver.h 的 yieyu::FftRadix2（头文件内联、旋转因子预计算）；
// fft_spectrum.cpp 的 FFT 在匿名命名空间里不可复用，故不另起第二套。
//
// 样本不足如实未知：分析时长 <6 秒、平台电平过低（静音/极弱）、或采样率
// 低到看不见 19.5kHz 以上区域时，verdict=未知且 cutoff/drop 清零，
// 只报 analyzed_seconds 让 UI 显示进度，不给不可靠的数字。
// ---------------------------------------------------------------------------
#ifndef YIEYU_LOSSLESS_H
#define YIEYU_LOSSLESS_H

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#include "convolver.h"  // yieyu::FftRadix2

namespace yieyu {

enum class LosslessVerdict : int {
    kUnknown = 0,        // 样本不足 / 太安静 / 采样率太低，判不了
    kLikelyLossless = 1, // 大概率真无损（内容铺到顶上，没有墙）
    kSuspect320k = 2,    // 疑似 320k 转码（硬墙在 15.8kHz 以上）
    kSuspectMidLow = 3,  // 疑似中低码率转码（硬墙在 15.8kHz 以下）
    kNaturalDecay = 4,   // 高频自然衰减，判不了（不猜）
};

struct LosslessReport {
    float cutoff_hz = 0.0f;       // 边缘估计；未知时为 0
    float drop_db = 0.0f;         // 平台到顶端三带中位数的跌落；未知时为 0
    int confidence = 0;           // 0..100，对结论的确定度（不是音质分）
    LosslessVerdict verdict = LosslessVerdict::kUnknown;
    float analyzed_seconds = 0.0f;
};

class LosslessCore {
public:
    // ---- 判决阈值（依据见文件头；改动前先读 AUDIO-CORE.md 第八节）----
    static constexpr double kEdgeCriterionDb = 25.0;   // 边缘判据 = 平台 -25dB
    static constexpr double kHardDropDb = 60.0;        // drop≥60 硬截断
    static constexpr double kNaturalDropDb = 40.0;     // drop<40 自然衰减
    static constexpr double kLosslessEdgeHz = 19500.0; // 边缘≥19.5k 大概率真无损
    static constexpr double k320kEdgeHz = 15800.0;     // 硬墙≥15.8k 疑似 320k
    static constexpr double kMinSeconds = 6.0;         // 不足 6 秒不判
    static constexpr double kFullDataSeconds = 12.0;   // 12 秒数据量满分
    static constexpr double kMinPlatformDb = -55.0;    // 平台低于此视为没内容
    static constexpr int kMinVerdictRate = 42000;      // 奈奎斯特须盖住 19.5k+

    bool configure(int sample_rate) {
        if (sample_rate < 8000 || sample_rate > 384000) return false;
        FftRadix2 fft;
        if (!fft.init(kFftSize)) return false;
        std::vector<float> window;
        try {
            window.assign(kFftSize, 0.0f);
        } catch (...) {
            return false;
        }
        for (int i = 0; i < kFftSize; ++i) {
            window[(size_t) i] =
                0.5f - 0.5f * (float) std::cos(2.0 * kPi * i / (kFftSize - 1));
        }
        // 每带的 bin 范围在配置期算死，feed 热路径只查表
        std::array<int, kBandCount> bin_lo{};
        std::array<int, kBandCount> bin_hi{};
        for (int b = 0; b < kBandCount; ++b) {
            const double lo_hz = band_lower_hz(b);
            const double hi_hz = lo_hz * kBandRatio;
            bin_lo[(size_t) b] = clamp_bin((int) std::ceil(lo_hz * kFftSize / sample_rate));
            bin_hi[(size_t) b] = clamp_bin((int) std::ceil(hi_hz * kFftSize / sample_rate));
            if (bin_hi[(size_t) b] <= bin_lo[(size_t) b]) {
                bin_hi[(size_t) b] = bin_lo[(size_t) b] + 1;
            }
        }
        sample_rate_ = sample_rate;
        fft_ = std::move(fft);
        window_ = std::move(window);
        bin_lo_ = bin_lo;
        bin_hi_ = bin_hi;
        configured_ = true;
        clear_state();
        return true;
    }

    bool ready() const { return configured_; }
    int sample_rate() const { return sample_rate_; }

    /** 任意线程：只置标志，音频线程下一块 feed 开头真正清（见文件头） */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    /**
     * 音频线程：喂交错 PCM16（channels 1 或 2），只累积不判决。
     * 预分配、零锁；攒满一帧才做 FFT。@return 消费的帧数，参数非法返回 0。
     */
    int feed_i16(const int16_t *pcm, int frames, int channels) {
        if (!configured_ || pcm == nullptr || frames <= 0) return 0;
        if (channels < 1 || channels > 2) return 0;
        if (reset_pending_.exchange(false, std::memory_order_acq_rel)) clear_state();

        for (int f = 0; f < frames; ++f) {
            const float l = (float) pcm[(size_t) f * channels] / 32768.0f;
            const float r = channels == 2
                                ? (float) pcm[(size_t) f * channels + 1] / 32768.0f
                                : l;
            frame_[0][(size_t) fill_] = l;
            frame_[1][(size_t) fill_] = r;
            if (channels == 2) frame_stereo_ = true;
            ++fill_;
            ++fed_frames_;
            if (fill_ == kFftSize) {
                analyze_frame();
                // 50% 重叠：后半帧挪到前面继续攒
                std::memmove(&frame_[0][0], &frame_[0][kHop], kHop * sizeof(float));
                std::memmove(&frame_[1][0], &frame_[1][kHop], kHop * sizeof(float));
                fill_ = kHop;
                frame_stereo_ = channels == 2;
            }
        }
        total_frames_.store(fed_frames_, std::memory_order_release);
        return frames;
    }

    /** 非音频线程：读带谱快照做四层证据判决。不碰音频缓冲、不分配。 */
    LosslessReport report() const {
        LosslessReport out;
        if (!configured_ || reset_pending_.load(std::memory_order_acquire)) return out;

        Snapshot snap = snapshot();
        out.analyzed_seconds = (float) ((double) snap.total_frames / sample_rate_);
        if (out.analyzed_seconds < kMinSeconds || sample_rate_ < kMinVerdictRate) {
            return out;  // 样本不足 / 看不见顶端：如实未知，数字清零
        }

        const Evidence ev = evidence(snap.global.data());
        if (ev.platform_db < kMinPlatformDb) return out;  // 静音/极弱，没内容可判

        out.cutoff_hz = (float) ev.edge_hz;
        out.drop_db = (float) std::min(ev.drop_db, 120.0);
        out.verdict = verdict_of(ev);
        out.confidence = confidence_of(ev, snap, out.verdict, out.analyzed_seconds);
        return out;
    }

private:
    static constexpr double kPi = 3.14159265358979323846;
    static constexpr int kFftSize = 8192;
    static constexpr int kHop = kFftSize / 2;
    static constexpr int kSegments = 4;
    static constexpr double kSegmentSeconds = 3.0;  // 4 段 × 3 秒 = 12 秒窗口
    // 带表：[0,31) 平台带 1000·2^(i/12)（1~6kHz），[31,48) 边缘带
    // 8000·2^((i-31)/12)（8k~21.4kHz，顶带下沿 20159Hz）。6~8kHz 不参与判决。
    static constexpr int kPlatformBands = 31;
    static constexpr int kEdgeBands = 17;
    static constexpr int kBandCount = kPlatformBands + kEdgeBands;
    static constexpr double kBandRatio = 1.0594630943592953;  // 2^(1/12)

    using BandLevels = std::array<float, kBandCount>;  // 线性峰值幅度

    struct Snapshot {
        BandLevels global{};
        std::array<BandLevels, kSegments> segments{};
        uint64_t total_frames = 0;
    };

    struct Evidence {
        double platform_db = -240.0;
        double edge_hz = 0.0;
        double drop_db = 0.0;
        double top_db = -240.0;  // 顶端三带中位数（dB）
        bool has_edge = false;   // 有边缘带在判据之上
    };

    static double band_lower_hz(int band) {
        if (band < kPlatformBands) return 1000.0 * std::pow(2.0, band / 12.0);
        return 8000.0 * std::pow(2.0, (band - kPlatformBands) / 12.0);
    }

    static int clamp_bin(int bin) {
        return std::max(1, std::min(kFftSize / 2 - 1, bin));
    }

    /** 带峰值幅度 → dBFS（满幅正弦 ≈ 0dB：Hann 相干增益 0.5，故 ×2 校准） */
    static double level_db(float magnitude) {
        return 20.0 * std::log10(2.0 * (double) magnitude + 1e-12);
    }

    static double clamp01(double v) { return std::max(0.0, std::min(1.0, v)); }

    /** 音频线程独占：清全部累积状态（configure / reset 消费时调用） */
    void clear_state() {
        version_.fetch_add(1, std::memory_order_acq_rel);  // 奇：更新中
        for (auto &band : global_bands_) band.store(0.0f, std::memory_order_relaxed);
        for (auto &segment : segment_bands_) {
            for (auto &band : segment) band.store(0.0f, std::memory_order_relaxed);
        }
        total_frames_.store(0, std::memory_order_relaxed);
        version_.fetch_add(1, std::memory_order_release);  // 偶：稳定
        fed_frames_ = 0;
        fill_ = 0;
        frame_stereo_ = false;
        current_segment_ = 0;
        segment_cycle_ = 0;
    }

    /** 当前帧属于哪一段；段槽被新一轮复用时先清掉上一轮的带谱 */
    int segment_for(uint64_t frame_index) {
        const uint64_t segment_frames =
            (uint64_t) (kSegmentSeconds * (double) sample_rate_);
        const uint64_t slot = frame_index / segment_frames;
        const int segment = (int) (slot % kSegments);
        const uint64_t cycle = slot / kSegments;
        if (segment != current_segment_ || cycle != segment_cycle_) {
            // 进入新段槽：先清掉它上一轮（或首轮的空）带谱再开始累积
            version_.fetch_add(1, std::memory_order_acq_rel);
            for (auto &band : segment_bands_[(size_t) segment]) {
                band.store(0.0f, std::memory_order_relaxed);
            }
            version_.fetch_add(1, std::memory_order_release);
            current_segment_ = segment;
            segment_cycle_ = cycle;
        }
        return segment;
    }

    /** 音频线程：对攒满的一帧做 FFT，带峰值并入全局 + 当前分段峰值保持谱 */
    void analyze_frame() {
        const int segment = segment_for(fed_frames_ - kFftSize);
        BandLevels frame_peak{};
        const int channels = frame_stereo_ ? 2 : 1;
        for (int ch = 0; ch < channels; ++ch) {
            for (int i = 0; i < kFftSize; ++i) {
                re_[(size_t) i] = frame_[ch][(size_t) i] * window_[(size_t) i];
                im_[(size_t) i] = 0.0f;
            }
            fft_.forward(re_.data(), im_.data());
            const float norm = 2.0f / (float) kFftSize;
            for (int b = 0; b < kBandCount; ++b) {
                float peak = frame_peak[(size_t) b];
                for (int k = bin_lo_[(size_t) b]; k < bin_hi_[(size_t) b]; ++k) {
                    const float mag =
                        std::sqrt(re_[(size_t) k] * re_[(size_t) k] +
                                  im_[(size_t) k] * im_[(size_t) k]) *
                        norm;
                    if (mag > peak) peak = mag;
                }
                frame_peak[(size_t) b] = peak;
            }
        }
        // 单写者峰值保持：load-compare-store 即可，无需 CAS
        version_.fetch_add(1, std::memory_order_acq_rel);
        for (int b = 0; b < kBandCount; ++b) {
            raise(global_bands_[(size_t) b], frame_peak[(size_t) b]);
            raise(segment_bands_[(size_t) segment][(size_t) b], frame_peak[(size_t) b]);
        }
        version_.fetch_add(1, std::memory_order_release);
    }

    static void raise(std::atomic<float> &slot, float value) {
        if (value > slot.load(std::memory_order_relaxed)) {
            slot.store(value, std::memory_order_relaxed);
        }
    }

    /** report 侧快照：version 前后一致才算没撕裂，有界重试 */
    Snapshot snapshot() const {
        Snapshot snap;
        for (int attempt = 0; attempt < 16; ++attempt) {
            const uint64_t before = version_.load(std::memory_order_acquire);
            if (before & 1u) continue;  // feed 正在更新
            for (int b = 0; b < kBandCount; ++b) {
                snap.global[(size_t) b] =
                    global_bands_[(size_t) b].load(std::memory_order_relaxed);
                for (int s = 0; s < kSegments; ++s) {
                    snap.segments[(size_t) s][(size_t) b] =
                        segment_bands_[(size_t) s][(size_t) b].load(
                            std::memory_order_relaxed);
                }
            }
            snap.total_frames = total_frames_.load(std::memory_order_relaxed);
            if (version_.load(std::memory_order_acquire) == before) break;
        }
        return snap;
    }

    /** 一份带谱 → 平台/边缘/跌落三层证据（全局与分段共用同一套算法） */
    static Evidence evidence(const float *bands) {
        Evidence ev;
        for (int b = 0; b < kPlatformBands; ++b) {
            ev.platform_db = std::max(ev.platform_db, level_db(bands[b]));
        }
        const double criterion_db = ev.platform_db - kEdgeCriterionDb;
        // 从高往低找最高一个仍在判据之上的边缘带
        for (int e = kEdgeBands - 1; e >= 0; --e) {
            const int band = kPlatformBands + e;
            if (level_db(bands[band]) >= criterion_db) {
                ev.has_edge = true;
                // 顶带取下沿（保守）；其余取上沿——墙就在这带与上一带之间
                ev.edge_hz = (e == kEdgeBands - 1)
                                 ? band_lower_hz(band)
                                 : band_lower_hz(band) * kBandRatio;
                break;
            }
        }
        if (!ev.has_edge) ev.edge_hz = 8000.0;  // 8k 以上全在判据下：墙在 8k 以下
        double top[3];
        for (int i = 0; i < 3; ++i) {
            top[i] = level_db(bands[kBandCount - 3 + i]);
        }
        std::sort(top, top + 3);
        ev.top_db = top[1];
        ev.drop_db = ev.platform_db - ev.top_db;
        return ev;
    }

    static LosslessVerdict verdict_of(const Evidence &ev) {
        if (ev.edge_hz >= kLosslessEdgeHz) return LosslessVerdict::kLikelyLossless;
        if (ev.drop_db < kHardDropDb) return LosslessVerdict::kNaturalDecay;
        return ev.edge_hz >= k320kEdgeHz ? LosslessVerdict::kSuspect320k
                                         : LosslessVerdict::kSuspectMidLow;
    }

    int confidence_of(const Evidence &ev, const Snapshot &snap,
                      LosslessVerdict verdict, double analyzed_seconds) const {
        // 证据分：结论离分界线越远越确定
        double evidence_score;
        if (verdict == LosslessVerdict::kLikelyLossless) {
            // 顶端高出判据越多越像真铺满（顶端≈平台时满分）
            const double margin = ev.top_db - (ev.platform_db - kEdgeCriterionDb);
            evidence_score = clamp01(margin / 15.0);
        } else if (verdict == LosslessVerdict::kNaturalDecay) {
            // drop 离 40 越远越像真自然衰减；40~60 灰区证据为 0
            evidence_score = clamp01((kNaturalDropDb - ev.drop_db) / 40.0);
        } else {
            evidence_score = clamp01((ev.drop_db - kNaturalDropDb) / 40.0);
        }
        const double score = 0.45 * evidence_score +
                             0.35 * consistency_score(snap) +
                             0.20 * clamp01(analyzed_seconds / kFullDataSeconds);
        // 「判不了」本身就不该给高置信：自然衰减整体缩放至 40 以内
        const double scale = verdict == LosslessVerdict::kNaturalDecay ? 40.0 : 100.0;
        return (int) std::lround(scale * score);
    }

    /** 分段一致性：各段边缘取 log2 标准差，0 满分、≥2 带宽（1/6 倍频程）零分 */
    double consistency_score(const Snapshot &snap) const {
        double log_edges[kSegments];
        int valid = 0;
        for (int s = 0; s < kSegments; ++s) {
            const Evidence ev = evidence(snap.segments[(size_t) s].data());
            if (ev.platform_db >= kMinPlatformDb && ev.has_edge) {
                log_edges[valid++] = std::log2(ev.edge_hz);
            }
        }
        if (valid < 2) return 0.5;  // 段数不够：中性，不奖不罚
        double mean = 0.0;
        for (int i = 0; i < valid; ++i) mean += log_edges[i];
        mean /= valid;
        double variance = 0.0;
        for (int i = 0; i < valid; ++i) {
            const double d = log_edges[i] - mean;
            variance += d * d;
        }
        const double stddev = std::sqrt(variance / valid);
        return clamp01(1.0 - stddev / (2.0 / 12.0));
    }

    // ---- 配置（configure 后不变）----
    bool configured_ = false;
    int sample_rate_ = 0;
    FftRadix2 fft_;
    std::vector<float> window_;
    std::array<int, kBandCount> bin_lo_{};
    std::array<int, kBandCount> bin_hi_{};

    // ---- 跨线程累积状态（音频线程单写，report 只读）----
    std::array<std::atomic<float>, kBandCount> global_bands_{};
    std::array<std::array<std::atomic<float>, kBandCount>, kSegments> segment_bands_{};
    std::atomic<uint64_t> total_frames_{0};
    std::atomic<uint64_t> version_{0};
    std::atomic<bool> reset_pending_{false};

    // ---- 音频线程独占状态（预分配，热路径零分配）----
    float frame_[2][kFftSize] = {};
    std::array<float, kFftSize> re_{};
    std::array<float, kFftSize> im_{};
    int fill_ = 0;
    bool frame_stereo_ = false;
    uint64_t fed_frames_ = 0;
    int current_segment_ = 0;
    uint64_t segment_cycle_ = 0;
};

}  // namespace yieyu

#endif
