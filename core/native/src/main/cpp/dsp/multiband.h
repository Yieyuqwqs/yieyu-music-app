// ---------------------------------------------------------------------------
// 四段压缩 + 激励器内核（纯 C++17，无 JNI 依赖）。
//
// 分频：Linkwitz-Riley 4 阶（两级 Butterworth biquad 级联，Q=1/√2）
// 二叉树，三个分频点 200Hz / 1kHz / 4kHz：
//       先按 1kHz 分低/高，低半再按 200Hz 分，高半再按 4kHz 分。
//   LR 分频的低+高之和是全通，但树形叠加时两半经历的全通相位不同，
//   直接相加会在分频点附近挖坑（实测 1kHz 处 -1.9dB）。修法是标准
//   全通补偿：低半补一个 4kHz 全通、高半补一个 200Hz 全通（全通 =
//   同分频点 LR 低+高之和），四段之和严格等于全通串联：全段增益 0dB、
//   不压缩、激励 0 时幅频平坦（主机测试验证 <0.5dB），只差相位旋转。
//   采样率低时分频点钳到 0.4·rate 以内并保持次序（8k 时为 200/1k/3.2k）。
//
// 每段压缩：声道联动峰值包络（取各声道该段绝对值最大，立体声像不漂移），
//   攻击/释放时间按段区分（低频慢攻击防波形失真、高频快攻击抓齿音），
//   6dB 软拐点，增益衰减在 dB 域一阶平滑（防拉链噪声/抽吸）。
//   手动参数：每段增益（makeup，-12..+12dB）与阈值（-48..0dB）；
//   压缩比由预设给出（1..20），手动改增益/阈值时压缩比保留预设值。
//
// 激励器：从中高+高频段（1kHz 以上，压缩后）取源 s，
//   谐波残差 h = tanh(3s)/3 - s（小信号展开 ≈ -3s³，几乎纯三次谐波，
//   基频基本抵消），按 amount 0..1 以 1.5 倍混回总和。
//   这是真谐波生成（奇次为主），不是高频 EQ 抬升——抬 EQ 只放大已有
//   高频，激励器在原信号没有的频点上造出谐波，听感是「空气感/亮度」。
//
// 末端软限幅：|x|≤0.85 线性直通，超出按 tanh 渐近 0.98，永不硬削波。
//   只在本模块启用时存在；关闭时 process 逐字节直通（memcpy），
//   会话层更是完全不调用本内核——「关掉就一个样本都不改」。
//
// 线程与实时性（与 vocal.h 同纪律）：
//   · configure 只在创建线程调用；process 单音频线程调用；
//   · 全部参数经 atomic 跨线程传递，无锁；目标值在音频线程逐样本
//     一阶平滑到当前值，拖推子不咔哒；
//   · 全部状态定长数组（声道 ≤8），process 零分配、零锁、零系统调用；
//   · 启用上升沿清滤波/包络状态（关闭期间状态是旧音频的，留着会串音）。
//
// 预设表是唯一数据源：Kotlin UI 选预设时经 C ABI 读回这张表填推子，
// 再以显式参数下发/持久化，界面与内核不会各存一份对不上。
// ---------------------------------------------------------------------------

#ifndef YIEYU_MULTIBAND_H
#define YIEYU_MULTIBAND_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace yieyu {
namespace multiband {

constexpr int kBands = 4;
// 预设编号：0=平坦（不压缩的起点）1=低音增强 2=人声清晰 3=高频空气感
// 自定义不是预设——手动改任一推子后 UI 把预设标为自定义，参数显式下发。
constexpr int kPresetFlat = 0;
constexpr int kPresetBass = 1;
constexpr int kPresetVocal = 2;
constexpr int kPresetAir = 3;
constexpr int kPresetCount = 4;

struct Params {
    float gain_db[kBands];
    float threshold_db[kBands];
    float ratio[kBands];
    float exciter;  // 0..1
};

/** 预设表（唯一数据源）。非法编号返回 false 且不写 out。 */
inline bool presetParams(int preset, Params *out) {
    if (out == nullptr) return false;
    //          段:   低频<200   中低200-1k  中高1k-4k   高频>4k
    static const Params kPresets[kPresetCount] = {
        // 平坦：阈值 0dB + 压缩比 1 = 不压缩，增益全 0，激励关
        {{0.0f, 0.0f, 0.0f, 0.0f}, {0.0f, 0.0f, 0.0f, 0.0f},
         {1.0f, 1.0f, 1.0f, 1.0f}, 0.0f},
        // 低音增强：低频段大幅 makeup + 3:1 压住峰值防糊，中低跟抬
        {{6.0f, 2.0f, 0.0f, 0.0f}, {-18.0f, -20.0f, -22.0f, -24.0f},
         {3.0f, 2.0f, 2.0f, 2.0f}, 0.15f},
        // 人声清晰：压低频让位，中高（齿音/清晰度区）抬升 + 较强压缩拉近
        {{-2.0f, 1.0f, 4.0f, 1.0f}, {-20.0f, -18.0f, -16.0f, -20.0f},
         {2.0f, 3.0f, 3.0f, 2.0f}, 0.35f},
        // 高频空气感：高频段抬升 + 激励拉高造谐波，中高轻抬过渡
        {{0.0f, 0.0f, 1.0f, 5.0f}, {-22.0f, -22.0f, -20.0f, -18.0f},
         {2.0f, 2.0f, 2.0f, 3.0f}, 0.7f},
    };
    if (preset < 0 || preset >= kPresetCount) return false;
    *out = kPresets[preset];
    return true;
}

class MultibandCore {
public:
    static constexpr int kMaxChannels = 8;

    MultibandCore() = default;
    MultibandCore(const MultibandCore &) = delete;
    MultibandCore &operator=(const MultibandCore &) = delete;

    /** 创建线程调用。采样率 8k..768k，声道 1..8；失败返回 false。 */
    bool configure(int sample_rate, int channels) {
        if (sample_rate < 8000 || sample_rate > 768000) return false;
        if (channels < 1 || channels > kMaxChannels) return false;
        sample_rate_ = sample_rate;
        channels_ = channels;
        // 分频点钳进 Nyquist 安全区并保持次序（低采样率时高频段变窄，如实如此）
        const float cap = 0.4f * (float) sample_rate;
        cross_hz_[0] = std::min(200.0f, cap * 0.25f);
        cross_hz_[1] = std::min(1000.0f, cap * 0.5f);
        cross_hz_[2] = std::min(4000.0f, cap);
        // 树形分频：节点 0=1kHz 分低/高，节点 1=低半按 200Hz，节点 2=高半按 4kHz
        // 节点 3/4 是全通补偿（低半补 4kHz 全通、高半补 200Hz 全通，见文件头）
        setCrossover(0, cross_hz_[1]);
        setCrossover(1, cross_hz_[0]);
        setCrossover(2, cross_hz_[2]);
        setCrossover(3, cross_hz_[2]);
        setCrossover(4, cross_hz_[0]);
        // 包络/平滑系数按真实采样率算，不写死帧数
        const float attack_ms[kBands] = {10.0f, 6.0f, 3.0f, 2.0f};
        const float release_ms[kBands] = {180.0f, 140.0f, 110.0f, 90.0f};
        for (int b = 0; b < kBands; ++b) {
            attack_[b] = onePole(attack_ms[b]);
            release_[b] = onePole(release_ms[b]);
        }
        param_alpha_ = onePole(8.0f);   // 推子目标平滑 ~8ms
        gain_alpha_ = onePole(4.0f);    // 增益衰减平滑 ~4ms（包络已平滑过一层）
        clearState();
        // 当前值直接对齐默认目标（平坦），首次启用不从旧值滑过来
        snapParamsToTargets();
        return true;
    }

    // ---- 参数（任意线程写，音频线程读，全部无锁）----
    void setEnabled(bool enabled) {
        enabled_.store(enabled, std::memory_order_relaxed);
    }
    bool enabled() const { return enabled_.load(std::memory_order_relaxed); }

    /**
     * 整组参数一次下发：任一非有限值整组拒绝并保持旧值（不半更新）；
     * 有限值钳到合法区间：增益 ±12dB、阈值 -48..0dB、压缩比 1..20、激励 0..1。
     */
    bool setParams(const Params &params) {
        if (!std::isfinite(params.exciter)) return false;
        for (int b = 0; b < kBands; ++b) {
            if (!std::isfinite(params.gain_db[b]) ||
                !std::isfinite(params.threshold_db[b]) ||
                !std::isfinite(params.ratio[b])) {
                return false;
            }
        }
        for (int b = 0; b < kBands; ++b) {
            gain_target_[b].store(clamp(params.gain_db[b], -12.0f, 12.0f),
                                  std::memory_order_relaxed);
            threshold_target_[b].store(
                clamp(params.threshold_db[b], -48.0f, 0.0f),
                std::memory_order_relaxed);
            ratio_target_[b].store(clamp(params.ratio[b], 1.0f, 20.0f),
                                   std::memory_order_relaxed);
        }
        exciter_target_.store(clamp(params.exciter, 0.0f, 1.0f),
                              std::memory_order_relaxed);
        return true;
    }

    /** 读回当前目标参数（UI/自检用） */
    void params(Params *out) const {
        if (out == nullptr) return;
        for (int b = 0; b < kBands; ++b) {
            out->gain_db[b] = gain_target_[b].load(std::memory_order_relaxed);
            out->threshold_db[b] =
                threshold_target_[b].load(std::memory_order_relaxed);
            out->ratio[b] = ratio_target_[b].load(std::memory_order_relaxed);
        }
        out->exciter = exciter_target_.load(std::memory_order_relaxed);
    }

    /** 任意线程可调：只置标志，音频线程在下一块 process 开头清状态 */
    void reset() { reset_pending_.store(true, std::memory_order_release); }

    int channels() const { return channels_; }
    int sampleRate() const { return sample_rate_; }
    /** 实际分频点（低采样率被钳过时 UI 如实标注用） */
    float crossoverHz(int index) const {
        return (index >= 0 && index < 3) ? cross_hz_[index] : 0.0f;
    }

    /**
     * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
     * @return 处理的帧数；参数非法返回 0（调用方回退）。
     * 关闭时逐字节直通。单音频线程调用，零分配零锁。
     */
    int process_i16(const int16_t *in, int16_t *out, int sample_count) {
        if (in == nullptr || out == nullptr || sample_count <= 0 ||
            channels_ < 1) {
            return 0;
        }
        const int frames = sample_count / channels_;
        const int tail = sample_count - frames * channels_;
        if (!enabled_.load(std::memory_order_relaxed)) {
            was_enabled_ = false;
            if (out != in) {
                std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));
            }
            return frames;
        }
        if (!was_enabled_ ||
            reset_pending_.exchange(false, std::memory_order_acq_rel)) {
            // 上升沿/seek：旧音频的滤波与包络状态一律丢弃，从干净状态起
            clearState();
            snapParamsToTargets();
            was_enabled_ = true;
        }

        // 目标参数整块只读一次原子快照：逐帧读 13 个 atomic 是纯浪费，
        // 推子变化晚一块（<=~21ms）生效，8ms 平滑本身就盖住了这个粒度。
        Params targets;
        params(&targets);
        for (int f = 0; f < frames; ++f) {
            // 参数平滑逐帧推进（整组同速，段间相对关系不漂移）
            smoothParams(targets);

            // 1) 分频：每声道出四段
            float band[kMaxChannels][kBands];
            for (int ch = 0; ch < channels_; ++ch) {
                const float x = (float) in[(size_t) f * channels_ + ch] *
                                (1.0f / 32768.0f);
                float low_half, high_half;
                split(0, ch, x, &low_half, &high_half);
                split(1, ch, allpass(3, ch, low_half),
                      &band[ch][0], &band[ch][1]);
                split(2, ch, allpass(4, ch, high_half),
                      &band[ch][2], &band[ch][3]);
            }

            // 2) 每段联动包络 + 增益衰减（dB 域）
            float band_gain[kBands];
            for (int b = 0; b < kBands; ++b) {
                float peak = 0.0f;
                for (int ch = 0; ch < channels_; ++ch) {
                    peak = std::max(peak, std::fabs(band[ch][b]));
                }
                float &env = envelope_[b];
                const float alpha = peak > env ? attack_[b] : release_[b];
                env += (peak - env) * alpha;
                // 20*log10(x) == 6.0206*log2(x)：log2f 比 log10f 便宜，
                // 每帧每段都要算，4 段 x 48k 就是 19 万次/秒的差。
                const float env_db = 6.0205999f * std::log2(env + 1e-9f);
                const float reduction =
                    gainReductionDb(env_db, threshold_[b], ratio_[b]);
                // 衰减量平滑：包络已滤过一层，这里再压一层防泵动
                reduction_db_[b] += (reduction - reduction_db_[b]) * gain_alpha_;
                // 10^(db/20) == 2^(db*log2(10)/20)，同理换 exp2f。
                band_gain[b] = std::exp2((gain_db_[b] - reduction_db_[b]) *
                                         0.16609640f);
            }

            // 3) 合成 + 激励 + 软限幅
            for (int ch = 0; ch < channels_; ++ch) {
                float sum = 0.0f;
                for (int b = 0; b < kBands; ++b) {
                    sum += band[ch][b] * band_gain[b];
                }
                if (exciter_ > 0.0f) {
                    const float source = band[ch][2] * band_gain[2] +
                                         band[ch][3] * band_gain[3];
                    const float harmonic =
                        std::tanh(3.0f * source) / 3.0f - source;
                    sum += exciter_ * 1.5f * harmonic;
                }
                out[(size_t) f * channels_ + ch] = toI16(softLimit(sum));
            }
        }
        if (tail > 0 && out != in) {
            const size_t offset = (size_t) frames * (size_t) channels_;
            std::memmove(out + offset, in + offset,
                         (size_t) tail * sizeof(int16_t));
        }
        return frames;
    }

private:
    struct Biquad {
        float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f, a1 = 0.0f, a2 = 0.0f;
        float z1[kMaxChannels] = {};
        float z2[kMaxChannels] = {};
        float process(int ch, float x) {
            const float y = b0 * x + z1[ch];
            z1[ch] = b1 * x - a1 * y + z2[ch];
            z2[ch] = b2 * x - a2 * y;
            return y;
        }
        void clear() {
            for (int ch = 0; ch < kMaxChannels; ++ch) z1[ch] = z2[ch] = 0.0f;
        }
    };
    // 一个分频节点 = LP 两级 + HP 两级（LR4）
    struct Crossover {
        Biquad lp[2];
        Biquad hp[2];
    };

    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
    float onePole(float ms) const {
        return (float) (1.0 - std::exp(-1.0 / ((double) sample_rate_ *
                                                (double) ms * 0.001)));
    }
    static int16_t toI16(float v) {
        if (!(v == v)) v = 0.0f;  // NaN 兜底
        v = clamp(v, -1.0f, 1.0f);
        return (int16_t) std::lrint(v * 32767.0f);
    }
    /**
     * 末端软限幅：0.85 内线性，超出 tanh 渐近 0.98（约 -0.18dBFS 天花板）。
     * 渐近线不取 1.0：float tanh 饱和时会精确等于 1.0 顶到满量程，
     * 留 0.02 余量保证样本永不等于 ±32767（无硬削波平台）。
     */
    static float softLimit(float x) {
        const float ax = std::fabs(x);
        if (ax <= 0.85f) return x;
        const float over = (ax - 0.85f) / 0.13f;
        const float y = 0.85f + 0.13f * std::tanh(over);
        return x < 0.0f ? -y : y;
    }
    /**
     * 软拐点增益衰减（正数 = 压掉多少 dB）。
     * 拐点宽 6dB：阈值下 3dB 起渐入，阈值上 3dB 后全额按压缩比。
     */
    static float gainReductionDb(float env_db, float threshold_db, float ratio) {
        const float slope = 1.0f - 1.0f / ratio;  // ratio=1 时恒 0，不压缩
        const float over = env_db - threshold_db;
        constexpr float kKnee = 6.0f;
        if (over <= -kKnee * 0.5f) return 0.0f;
        if (over >= kKnee * 0.5f) return slope * over;
        const float t = over + kKnee * 0.5f;  // 0..kKnee
        return slope * t * t / (2.0f * kKnee);
    }

    /** RBJ Butterworth（Q=1/√2）低/高通系数，两级同系数级联即 LR4 */
    void setCrossover(int node, float freq_hz) {
        const double w = 2.0 * 3.14159265358979323846 * (double) freq_hz /
                         (double) sample_rate_;
        const double cos_w = std::cos(w);
        const double alpha = std::sin(w) / (2.0 * 0.7071067811865476);
        const double a0 = 1.0 + alpha;
        Crossover &cross = crossovers_[node];
        for (int stage = 0; stage < 2; ++stage) {
            Biquad &lp = cross.lp[stage];
            lp.b0 = (float) ((1.0 - cos_w) * 0.5 / a0);
            lp.b1 = (float) ((1.0 - cos_w) / a0);
            lp.b2 = lp.b0;
            lp.a1 = (float) (-2.0 * cos_w / a0);
            lp.a2 = (float) ((1.0 - alpha) / a0);
            Biquad &hp = cross.hp[stage];
            hp.b0 = (float) ((1.0 + cos_w) * 0.5 / a0);
            hp.b1 = (float) (-(1.0 + cos_w) / a0);
            hp.b2 = hp.b0;
            hp.a1 = lp.a1;
            hp.a2 = lp.a2;
        }
    }
    void split(int node, int ch, float x, float *low, float *high) {
        Crossover &cross = crossovers_[node];
        *low = cross.lp[1].process(ch, cross.lp[0].process(ch, x));
        *high = cross.hp[1].process(ch, cross.hp[0].process(ch, x));
    }
    /** LR 全通 = 同节点低+高之和（幅频恒 1，只转相位） */
    float allpass(int node, int ch, float x) {
        float low, high;
        split(node, ch, x, &low, &high);
        return low + high;
    }

    void clearState() {
        for (auto &cross : crossovers_) {
            for (auto &stage : cross.lp) stage.clear();
            for (auto &stage : cross.hp) stage.clear();
        }
        for (int b = 0; b < kBands; ++b) {
            envelope_[b] = 0.0f;
            reduction_db_[b] = 0.0f;
        }
    }
    void snapParamsToTargets() {
        for (int b = 0; b < kBands; ++b) {
            gain_db_[b] = gain_target_[b].load(std::memory_order_relaxed);
            threshold_[b] =
                threshold_target_[b].load(std::memory_order_relaxed);
            ratio_[b] = ratio_target_[b].load(std::memory_order_relaxed);
        }
        exciter_ = exciter_target_.load(std::memory_order_relaxed);
    }
    void smoothParams(const Params &targets) {
        for (int b = 0; b < kBands; ++b) {
            gain_db_[b] += (targets.gain_db[b] - gain_db_[b]) * param_alpha_;
            threshold_[b] += (targets.threshold_db[b] - threshold_[b]) * param_alpha_;
            ratio_[b] += (targets.ratio[b] - ratio_[b]) * param_alpha_;
        }
        exciter_ += (targets.exciter - exciter_) * param_alpha_;
        if (exciter_ < 1e-4f && targets.exciter == 0.0f) {
            exciter_ = 0.0f;  // 真归零，激励支路整段跳过
        }
    }

    // ---- 配置（configure 后不变）----
    int sample_rate_ = 0;
    int channels_ = 0;
    float cross_hz_[3] = {200.0f, 1000.0f, 4000.0f};
    float attack_[kBands] = {};
    float release_[kBands] = {};
    float param_alpha_ = 0.0f;
    float gain_alpha_ = 0.0f;

    // ---- 跨线程参数（默认平坦：不压缩、零增益、激励关）----
    std::atomic<bool> enabled_{false};
    std::atomic<float> gain_target_[kBands] = {};
    std::atomic<float> threshold_target_[kBands] = {};
    std::atomic<float> ratio_target_[kBands] = {
        std::atomic<float>(1.0f), std::atomic<float>(1.0f),
        std::atomic<float>(1.0f), std::atomic<float>(1.0f)};
    std::atomic<float> exciter_target_{0.0f};
    std::atomic<bool> reset_pending_{false};

    // ---- 音频线程独占状态 ----
    Crossover crossovers_[5];
    float envelope_[kBands] = {};
    float reduction_db_[kBands] = {};
    float gain_db_[kBands] = {};
    float threshold_[kBands] = {};
    float ratio_[kBands] = {1.0f, 1.0f, 1.0f, 1.0f};
    float exciter_ = 0.0f;
    bool was_enabled_ = false;
};

}  // namespace multiband
}  // namespace yieyu

#endif  // YIEYU_MULTIBAND_H
