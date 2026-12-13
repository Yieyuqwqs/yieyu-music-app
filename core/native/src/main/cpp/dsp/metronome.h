// ---------------------------------------------------------------------------
// 节拍器内核（纯 C++17）：样本级精确的咔哒声合成 + 拍号/重音调度。
//
// 为什么在 C++ 里逐样本排程而不是 Kotlin 定时器触发播放：
// Handler/协程 delay 的抖动是毫秒级，120BPM 下听得出忽快忽慢；
// 这里把「下一拍在第几个样本」写进渲染流，AudioTrack 连续拉取
// PCM，拍点误差为 0 样本。改 BPM 时按已走比例缩放剩余间隔，
// 不跳拍、不吞拍。重音拍 2000Hz、普通拍 1200Hz 正弦短促衰减
// （约 30ms），与机械节拍器的木鱼声同理：起音陡、尾巴短，
// 不糊拍点。beatPhase/beatInBar 供 UI 闪拍点（渲染线程写、
// UI 线程读，原子量）。
// ---------------------------------------------------------------------------

#ifndef YIEYU_METRONOME_H
#define YIEYU_METRONOME_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace yieyu {
namespace metronome {

class MetronomeCore {
public:
    static constexpr float kMinBpm = 30.0f;
    static constexpr float kMaxBpm = 300.0f;
    static constexpr int kMaxBeatsPerBar = 12;

    MetronomeCore() = default;
    MetronomeCore(const MetronomeCore &) = delete;
    MetronomeCore &operator=(const MetronomeCore &) = delete;

    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 192000) return false;
        if (channels < 1 || channels > 2) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        click_decay_ =
            (float) std::exp(-1.0 / (0.012 * (double) sample_rate));
        resetSchedule();
        return true;
    }

    /** BPM 30..300；非有限拒绝。播放中改速按比例缩放剩余间隔。 */
    bool setBpm(float bpm) {
        if (!std::isfinite(bpm)) return false;
        const float clamped = std::max(kMinBpm, std::min(kMaxBpm, bpm));
        bpm_.store(clamped, std::memory_order_relaxed);
        bpm_dirty_.store(true, std::memory_order_release);
        return true;
    }
    float bpm() const { return bpm_.load(std::memory_order_relaxed); }

    /** 配置声道数（JNI 容量校验 frames*channels 用） */
    int channels() const { return channels_; }

    /** 每小节拍数 1..12；accent_mask 第 i 位=第 i 拍重音（默认只重第一拍） */
    bool setBeatsPerBar(int beats, int accent_mask) {
        if (beats < 1 || beats > kMaxBeatsPerBar) return false;
        beats_per_bar_.store(beats, std::memory_order_relaxed);
        accent_mask_.store(accent_mask, std::memory_order_relaxed);
        return true;
    }
    int beatsPerBar() const {
        return beats_per_bar_.load(std::memory_order_relaxed);
    }

    /** 音量 0..1 */
    bool setVolume(float volume) {
        if (!std::isfinite(volume)) return false;
        volume_.store(std::max(0.0f, std::min(1.0f, volume)),
                      std::memory_order_relaxed);
        return true;
    }

    /** 从第一拍重音开始（下一次 render 的第一个样本就是拍点） */
    void start() { start_pending_.store(true, std::memory_order_release); }
    void stop() { running_.store(false, std::memory_order_release); }
    bool running() const { return running_.load(std::memory_order_relaxed); }

    /** 当前小节内拍序 0..beats-1（UI 闪点）；未运行为 -1 */
    int beatInBar() const { return beat_in_bar_.load(std::memory_order_relaxed); }
    /** 本拍已走比例 0..1（UI 拍点动画）；未运行为 0 */
    float beatPhase() const { return beat_phase_.load(std::memory_order_relaxed); }
    /** 累计已发拍数（诊断/验证） */
    long long totalBeats() const {
        return total_beats_.load(std::memory_order_relaxed);
    }

    /**
     * 渲染一块交错 PCM16（单/双声道同信号）。未运行输出全零。
     * 单渲染线程调用，零分配零锁。@return 渲染帧数。
     */
    int render_i16(int16_t *out, int frames) {
        if (out == nullptr || frames <= 0 || channels_ < 1) return 0;
        if (start_pending_.exchange(false, std::memory_order_acq_rel)) {
            resetSchedule();
            running_.store(true, std::memory_order_release);
        }
        if (!running_.load(std::memory_order_relaxed)) {
            std::memset(out, 0, (size_t) frames * channels_ * sizeof(int16_t));
            beat_in_bar_.store(-1, std::memory_order_relaxed);
            beat_phase_.store(0.0f, std::memory_order_relaxed);
            return frames;
        }
        if (bpm_dirty_.exchange(false, std::memory_order_acq_rel)) {
            // 按比例缩放：已走 fraction 不变，剩余样本换新间隔
            const double new_interval = intervalSamples();
            const double fraction =
                interval_ > 0.0 ? (double) samples_into_beat_ / interval_ : 0.0;
            interval_ = new_interval;
            samples_into_beat_ = (long long) (fraction * interval_);
        }
        const float volume = volume_.load(std::memory_order_relaxed);
        for (int f = 0; f < frames; ++f) {
            if (samples_into_beat_ >= (long long) std::llround(interval_)) {
                advanceBeat();
            }
            float sample = 0.0f;
            if (click_remaining_ > 0) {
                sample = click_amp_ * click_env_ *
                         (float) std::sin(click_phase_);
                click_phase_ += click_step_;
                click_env_ *= click_decay_;
                if (--click_remaining_ == 0 || click_env_ < 1e-4f) {
                    click_remaining_ = 0;
                }
            }
            const int16_t value = toI16(sample * volume);
            for (int ch = 0; ch < channels_; ++ch) {
                out[(size_t) f * channels_ + ch] = value;
            }
            ++samples_into_beat_;
        }
        beat_phase_.store(
            interval_ > 0.0
                ? (float) std::min(1.0, samples_into_beat_ / interval_)
                : 0.0f,
            std::memory_order_relaxed);
        return frames;
    }

private:
    double intervalSamples() const {
        return 60.0 * (double) sample_rate_ / (double) bpm();
    }

    void resetSchedule() {
        interval_ = sample_rate_ > 0 ? intervalSamples() : 0.0;
        // 设成已走满：首帧 render 立即触发第一拍（重音）
        samples_into_beat_ = (long long) std::llround(interval_);
        beat_counter_ = -1;
        click_remaining_ = 0;
        click_env_ = 0.0f;
        total_beats_.store(0, std::memory_order_relaxed);
        beat_in_bar_.store(-1, std::memory_order_relaxed);
        beat_phase_.store(0.0f, std::memory_order_relaxed);
    }

    void advanceBeat() {
        samples_into_beat_ = 0;
        ++beat_counter_;
        total_beats_.fetch_add(1, std::memory_order_relaxed);
        const int beats = beatsPerBar();
        const int in_bar = (int) (beat_counter_ % beats);
        beat_in_bar_.store(in_bar, std::memory_order_relaxed);
        const bool accent =
            (accent_mask_.load(std::memory_order_relaxed) >> in_bar) & 1;
        const double freq = accent ? 2000.0 : 1200.0;
        click_amp_ = accent ? 0.75f : 0.5f;
        click_step_ = 2.0 * 3.14159265358979323846 * freq / sample_rate_;
        click_phase_ = 0.0;
        click_env_ = 1.0f;
        // 约 45ms 后包络衰到听不见，硬截断防尾巴糊下一拍
        click_remaining_ = (int) (0.045 * sample_rate_);
    }

    static int16_t toI16(float v) {
        if (!std::isfinite(v)) v = 0.0f;
        v = std::max(-1.0f, std::min(1.0f, v));
        return (int16_t) std::lrint(v * 32767.0f);
    }

    int sample_rate_ = 0;
    int channels_ = 0;
    float click_decay_ = 0.0f;

    std::atomic<float> bpm_{120.0f};
    std::atomic<int> beats_per_bar_{4};
    std::atomic<int> accent_mask_{1};
    std::atomic<float> volume_{0.8f};
    std::atomic<bool> running_{false};
    std::atomic<bool> start_pending_{false};
    std::atomic<bool> bpm_dirty_{false};
    std::atomic<int> beat_in_bar_{-1};
    std::atomic<float> beat_phase_{0.0f};
    std::atomic<long long> total_beats_{0};

    // 渲染线程独占
    double interval_ = 0.0;
    long long samples_into_beat_ = 0;
    long long beat_counter_ = -1;
    int click_remaining_ = 0;
    float click_amp_ = 0.0f;
    float click_env_ = 0.0f;
    double click_phase_ = 0.0;
    double click_step_ = 0.0;
};

}  // namespace metronome
}  // namespace yieyu

#endif  // YIEYU_METRONOME_H
