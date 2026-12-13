// ---------------------------------------------------------------------------
// 波形峰值 + 首尾静音检测内核（纯 C++17，无 JNI、无平台依赖）。
//
// 两件事共用同一个数据结构 PeakGrid：一排等宽的"格"，每格只记两样东西 ——
// 格内出现过的最大 |样本|，和"这格到底测没测过"。区别只在格宽：
//   - 波形：每桶（bucket）切 16 格，snapshot 时桶峰值 = 格峰值的 max，
//     桶覆盖率 = 已测格数 / 16；
//   - 静音：每格一个时间窗（默认 10ms），snapshot 时沿格扫描首尾静音段。
//
// 为什么是格而不是"每桶一个峰值 + 一个已填帧数"：
//   流式播放是渐进填充、seek 后还会乱序/重复填充同一段。格 + 覆盖位图让
//   feed 天然幂等（同格取 max、覆盖位只置不清），重复喂同一段不会把覆盖率
//   刷高，也不需要区间合并那套状态机。没测过的格与"测过且为零"严格区分：
//   未播放区域在 snapshot 里是"未知"（-1），绝不拿 0 冒充静音画假波形。
//
// 线程模型：feed 在音频线程（单写者），snapshot 可在 UI 线程并发读。
// 格峰值与覆盖位都是 relaxed 原子量，snapshot 不拿锁、不分配；
// feed 零分配、零锁，只做 abs/max 与一次原子或。
// ---------------------------------------------------------------------------
#ifndef YIEYU_WAVEFORM_H
#define YIEYU_WAVEFORM_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <utility>
#include <vector>

namespace yieyu {

/** total_frames 上限：cells 上限 2^22（静音），frame*cells 与 cell*total
 * 都 < 2^41 * 2^22 = 2^63，不溢出 int64。 */
inline constexpr int64_t kWaveformMaxTotalFrames = int64_t{1} << 41;
inline constexpr int kWaveformMaxChannels = 8;
inline constexpr int kWaveformMaxBuckets = 8192;
/** 每桶的格数：覆盖率分辨率 1/16 桶，240 桶时格栅约 8KB。 */
inline constexpr int kWaveformCellsPerBucket = 16;
/** 静音格数上限（10ms/格 ≈ 11.6 小时）；超了自动加宽窗，不失败。 */
inline constexpr int64_t kSilenceMaxCells = int64_t{1} << 22;

static_assert(std::atomic<uint16_t>::is_always_lock_free,
              "cell peak must be lock-free for the audio thread");
static_assert(sizeof(std::atomic<uint16_t>) == sizeof(uint16_t),
              "cell peak storage must stay 2 bytes");

/**
 * 等宽峰值格栅。帧 f 落入格 floor(f * cells / total)；
 * 格 c 覆盖的帧区间是 [ceil(c*total/cells), ceil((c+1)*total/cells))。
 */
class PeakGrid {
public:
    bool configure(int64_t total_frames, int64_t cells, int channels) {
        if (total_frames < 1 || total_frames > kWaveformMaxTotalFrames) return false;
        if (channels < 1 || channels > kWaveformMaxChannels) return false;
        // 格数不超过总帧数：否则会有永远测不到的空格，覆盖率到不了 1。
        cells = std::min(cells, total_frames);
        if (cells < 1) return false;
        std::vector<std::atomic<uint16_t>> peaks;
        std::vector<std::atomic<uint64_t>> covered;
        try {
            peaks = std::vector<std::atomic<uint16_t>>(static_cast<size_t>(cells));
            covered = std::vector<std::atomic<uint64_t>>(
                    static_cast<size_t>((cells + 63) / 64));
        } catch (...) {
            return false;
        }
        for (auto &peak : peaks) peak.store(0, std::memory_order_relaxed);
        for (auto &word : covered) word.store(0, std::memory_order_relaxed);
        total_frames_ = total_frames;
        cells_ = cells;
        channels_ = channels;
        peaks_ = std::move(peaks);
        covered_ = std::move(covered);
        return true;
    }

    void reset() {
        for (auto &peak : peaks_) peak.store(0, std::memory_order_relaxed);
        for (auto &word : covered_) word.store(0, std::memory_order_relaxed);
    }

    /**
     * 喂一段交错 PCM16，start_frame 是这段第一帧在整曲中的绝对帧位置。
     * 越界部分裁掉（start_frame 可为负、尾部可超出总长），返回实际接受的帧数。
     * 乱序、重叠、重复喂都安全：同格取 max。
     */
    int64_t feed_i16(const int16_t *in, int64_t start_frame, int64_t frame_count) {
        if (in == nullptr || frame_count <= 0 || cells_ == 0) return 0;
        // 先裁到 [0, total)：用差值判界，start+count 溢出也不会误判。
        // skip 不直接取 -start_frame（start=INT64_MIN 时溢出）：正负相加
        // frame_count+start_frame 恒在 int64 内，据此判是否整段在 0 之前。
        int64_t skip = 0;
        if (start_frame < 0) {
            skip = frame_count + start_frame <= 0 ? frame_count : -start_frame;
            start_frame += skip;
            frame_count -= skip;
        }
        // frame_count 耗尽时 start 仍可为极负，先挡再算 total-start 防溢出；
        // skip 超总帧上限的缓冲不可能真实存在，拒绝也防 skip*channels 溢出。
        if (frame_count <= 0 || skip > kWaveformMaxTotalFrames) return 0;
        frame_count = std::min(frame_count, total_frames_ - start_frame);
        if (frame_count <= 0) return 0;
        const int16_t *samples = in + skip * channels_;

        int64_t pos = start_frame;
        const int64_t end = start_frame + frame_count;
        while (pos < end) {
            const int64_t cell = cell_of(pos);
            const int64_t run_end = std::min(end, cell_begin(cell + 1));
            uint32_t run_peak = 0;
            const int16_t *p = samples + (pos - start_frame) * channels_;
            const int64_t run_samples = (run_end - pos) * channels_;
            for (int64_t i = 0; i < run_samples; ++i) {
                const int32_t v = p[i];
                const uint32_t mag = static_cast<uint32_t>(v < 0 ? -v : v);
                run_peak = std::max(run_peak, mag);
            }
            auto &slot = peaks_[static_cast<size_t>(cell)];
            if (run_peak > slot.load(std::memory_order_relaxed)) {
                slot.store(static_cast<uint16_t>(run_peak), std::memory_order_relaxed);
            }
            covered_[static_cast<size_t>(cell >> 6)].fetch_or(
                    uint64_t{1} << (cell & 63), std::memory_order_relaxed);
            pos = run_end;
        }
        return frame_count;
    }

    int64_t total_frames() const { return total_frames_; }
    int64_t cells() const { return cells_; }
    int channels() const { return channels_; }

    /** 格 c 的起始帧（c == cells 时返回 total_frames）。 */
    int64_t cell_begin(int64_t cell) const {
        if (cell >= cells_) return total_frames_;
        // ceil(cell * total / cells)，cell*total < 2^22 * 2^41 不溢出 int64
        return (cell * total_frames_ + cells_ - 1) / cells_;
    }

    bool cell_covered(int64_t cell) const {
        const uint64_t word =
                covered_[static_cast<size_t>(cell >> 6)].load(std::memory_order_relaxed);
        return (word >> (cell & 63)) & 1u;
    }

    /** 格内峰值 0..32768；未测过的格返回 0，须先看 cell_covered。 */
    uint32_t cell_peak(int64_t cell) const {
        return peaks_[static_cast<size_t>(cell)].load(std::memory_order_relaxed);
    }

    /** 已测格占比 0..1。格被喂过任意一帧即算已测，故是上界（误差 < 1 格）。 */
    float coverage() const {
        int64_t hit = 0;
        for (const auto &word : covered_) {
            hit += __builtin_popcountll(word.load(std::memory_order_relaxed));
        }
        return cells_ == 0 ? 0.0f
                           : static_cast<float>(hit) / static_cast<float>(cells_);
    }

private:
    int64_t cell_of(int64_t frame) const {
        return frame * cells_ / total_frames_;
    }

    int64_t total_frames_ = 0;
    int64_t cells_ = 0;
    int channels_ = 0;
    std::vector<std::atomic<uint16_t>> peaks_;
    std::vector<std::atomic<uint64_t>> covered_;
};

/** 波形：bucket_count 个桶，每桶 kWaveformCellsPerBucket 格。 */
class WaveformCore {
public:
    bool configure(int64_t total_frames, int bucket_count, int channels) {
        if (bucket_count < 1 || bucket_count > kWaveformMaxBuckets) return false;
        if (!grid_.configure(total_frames,
                             static_cast<int64_t>(bucket_count) * kWaveformCellsPerBucket,
                             channels)) {
            return false;
        }
        buckets_ = bucket_count;
        return true;
    }

    void reset() { grid_.reset(); }

    int64_t feed_i16(const int16_t *in, int64_t start_frame, int64_t frame_count) {
        return grid_.feed_i16(in, start_frame, frame_count);
    }

    int bucket_count() const { return buckets_; }
    int channels() const { return grid_.channels(); }
    int64_t total_frames() const { return grid_.total_frames(); }
    float coverage() const { return grid_.coverage(); }

    /**
     * 写出每桶峰值（0..1，未测过任何一格的桶为 -1 表示未知）与每桶覆盖率
     * （out_bucket_coverage 可为 nullptr）。返回全局覆盖率 0..1。
     * 调用方保证两个数组容量 >= bucket_count（C ABI 层已校验）。
     */
    float snapshot(float *out_peaks, float *out_bucket_coverage) const {
        const int64_t cells = grid_.cells();
        for (int bucket = 0; bucket < buckets_; ++bucket) {
            // 正常情况下每桶恰好 16 格；总帧数比格数还少时格被相邻桶共享，
            // 保证每桶至少看一格，不出现"喂满了却还有未知桶"。
            const int64_t begin = bucket * cells / buckets_;
            const int64_t end = std::max(begin + 1, (bucket + 1) * cells / buckets_);
            uint32_t peak = 0;
            int64_t hit = 0;
            for (int64_t cell = begin; cell < end; ++cell) {
                if (!grid_.cell_covered(cell)) continue;
                ++hit;
                peak = std::max(peak, grid_.cell_peak(cell));
            }
            out_peaks[bucket] = hit == 0 ? -1.0f
                                         : static_cast<float>(peak) / 32768.0f;
            if (out_bucket_coverage != nullptr) {
                out_bucket_coverage[bucket] =
                        static_cast<float>(hit) / static_cast<float>(end - begin);
            }
        }
        return grid_.coverage();
    }

private:
    PeakGrid grid_;
    int buckets_ = 0;
};

/** 静音检测结果。帧位置 -1 = 未知（相关区域还没测到），不要当 0 用。 */
struct SilenceResult {
    /** 首部静音结束帧（内容开始处）；0 = 无需裁剪；-1 = 未知。 */
    int64_t head_silence_end_frame = -1;
    /** 尾部静音开始帧（内容结束处）；total = 无需裁剪；-1 = 未知。 */
    int64_t tail_silence_start_frame = -1;
    float coverage = 0.0f;
};

/**
 * 首尾静音检测：每格一个时间窗（默认 10ms），格峰值 <= 阈值即静音格。
 *
 * 两道门限，防的误判不同：
 *   - min_silence：首/尾静音段短于它就不建议裁剪（正常歌曲的短前奏间隙、
 *     尾奏呼吸不该被剪掉），结果直接回 0 / total；
 *   - confirm：内容必须持续响过它才算"内容开始/结束"，静音段里孤立的
 *     爆点/咳嗽（短于 confirm）不会提前终止首部静音，尾部同理。
 *
 * 只给检测结果，不做跳过——跳过逻辑由播放器接。边界误差 < 一个窗，
 * 且方向保守：head 向上取整到格界之前（最多留一个窗的静音）、
 * tail 同理，不会剪进内容里。
 *
 * 未知语义：head 只有在从第 0 帧起连续测到第一段持续内容（或测满全曲）
 * 时才已知；seek 到中间先喂中间段，head/tail 都保持 -1，绝不猜。
 * 全曲无持续内容（全静音/只有爆点）且测满时 head=total、tail=0。
 */
class SilenceCore {
public:
    bool configure(int64_t total_frames, int sample_rate, int channels,
                   float threshold_dbfs, int min_silence_ms, int confirm_ms,
                   int window_ms) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (window_ms < 1 || window_ms > 1000) return false;
        // total 先卡在格栅上限内，后面 total+window/cells 换算才不溢出
        if (min_silence_ms < 0 || confirm_ms < 0 || total_frames < 1 ||
            total_frames > kWaveformMaxTotalFrames) return false;
        int64_t window_frames = std::max<int64_t>(
                1, static_cast<int64_t>(sample_rate) * window_ms / 1000);
        // 超长曲目自动加宽窗封顶格数，边界误差随之变大但内存有界。
        while ((total_frames + window_frames - 1) / window_frames > kSilenceMaxCells) {
            window_frames *= 2;
        }
        const int64_t cells = (total_frames + window_frames - 1) / window_frames;
        if (!grid_.configure(total_frames, cells, channels)) return false;
        sample_rate_ = sample_rate;
        window_frames_ = window_frames;
        min_silence_frames_ =
                static_cast<int64_t>(sample_rate) * min_silence_ms / 1000;
        confirm_cells_ = std::max<int64_t>(
                1, (static_cast<int64_t>(sample_rate) * confirm_ms / 1000 +
                    window_frames - 1) /
                           window_frames);
        set_threshold_dbfs(threshold_dbfs);
        return true;
    }

    void reset() { grid_.reset(); }

    int64_t feed_i16(const int16_t *in, int64_t start_frame, int64_t frame_count) {
        return grid_.feed_i16(in, start_frame, frame_count);
    }

    /** 阈值可后改：格峰值都留着，改完重新 snapshot 即可，不用重喂。 */
    void set_threshold_dbfs(float threshold_dbfs) {
        const float db = std::isfinite(threshold_dbfs)
                                 ? std::clamp(threshold_dbfs, -120.0f, 0.0f)
                                 : -50.0f;
        threshold_amp_ = 32768.0 * std::pow(10.0, db / 20.0);
    }

    void set_min_silence_ms(int min_silence_ms) {
        if (min_silence_ms >= 0) {
            min_silence_frames_ =
                    static_cast<int64_t>(sample_rate_) * min_silence_ms / 1000;
        }
    }

    int channels() const { return grid_.channels(); }
    int64_t total_frames() const { return grid_.total_frames(); }
    float coverage() const { return grid_.coverage(); }

    SilenceResult snapshot() const {
        SilenceResult result;
        result.coverage = grid_.coverage();
        result.head_silence_end_frame = scan_head();
        result.tail_silence_start_frame = scan_tail();
        return result;
    }

private:
    enum class Cell { kUnknown, kSilent, kLoud };

    Cell cell_state(int64_t cell) const {
        if (!grid_.cell_covered(cell)) return Cell::kUnknown;
        return grid_.cell_peak(cell) <= threshold_amp_ ? Cell::kSilent : Cell::kLoud;
    }

    /**
     * 从一端向内找第一段"持续响"的格段，返回其靠外一侧的帧边界。
     * direction=+1 从头扫（返回段首帧），-1 从尾扫（返回段尾帧）。
     * 扫到未知格且还没确认内容、或爆点段被未知格截断 -> -1（未知）；
     * 扫满全曲仍无持续内容 -> 返回对端边界（head=total / tail=0）。
     */
    int64_t scan_from(int direction) const {
        const int64_t cells = grid_.cells();
        int64_t i = direction > 0 ? 0 : cells - 1;
        const auto inside = [&](int64_t idx) { return idx >= 0 && idx < cells; };
        while (inside(i)) {
            const Cell state = cell_state(i);
            if (state == Cell::kUnknown) return -1;
            if (state == Cell::kSilent) {
                i += direction;
                continue;
            }
            const int64_t run_begin = i;
            while (inside(i) && cell_state(i) == Cell::kLoud) i += direction;
            const int64_t run_cells = direction > 0 ? i - run_begin : run_begin - i;
            if (run_cells >= confirm_cells_) {
                // 段靠外一侧的格界：从头扫是 run_begin 格的起点，
                // 从尾扫是 run_begin 格的终点（= 下一格起点）。
                return direction > 0 ? grid_.cell_begin(run_begin)
                                     : grid_.cell_begin(run_begin + 1);
            }
            if (inside(i) && cell_state(i) == Cell::kUnknown) return -1;
            // 短爆点：跳过它继续找，静音段视为未被打断。
        }
        return direction > 0 ? grid_.total_frames() : 0;
    }

    int64_t scan_head() const {
        const int64_t head = scan_from(+1);
        if (head < 0) return -1;
        // 静音太短不裁（全静音 head==total 除外，那是"无内容"信号）。
        return head < min_silence_frames_ && head < grid_.total_frames() ? 0 : head;
    }

    int64_t scan_tail() const {
        const int64_t tail = scan_from(-1);
        if (tail < 0) return -1;
        const int64_t total = grid_.total_frames();
        return total - tail < min_silence_frames_ && tail > 0 ? total : tail;
    }

    PeakGrid grid_;
    int sample_rate_ = 0;
    int64_t window_frames_ = 0;
    int64_t min_silence_frames_ = 0;
    int64_t confirm_cells_ = 1;
    double threshold_amp_ = 0.0;
};

}  // namespace yieyu

#endif  // YIEYU_WAVEFORM_H
