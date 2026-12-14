/* 会话式音频处理（P3）。 */
#include "audio_engine.h"
#include "conv_abi.h"
#include "analyzer.h"
#include "crossfeed_abi.h"
#include "orbit8d_abi.h"
#include "headphone_eq_abi.h"
#include "eq31_abi.h"
#include "expander_abi.h"
#include "air_abi.h"
#include "hrtf_abi.h"
#include "lossless_abi.h"
#include "multiband_abi.h"
#include "loudness_abi.h"
#include "restore_abi.h"
#include "reverb_abi.h"
#include "surround_abi.h"
#include "vinyl_abi.h"
#include "vocal_abi.h"

#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <ctime>
#include <memory>
#include <mutex>
#include <new>
#include <unordered_map>
#include <utility>
#include <vector>

namespace {

template <typename T, void (*Destroy)(T *)>
struct Holder {
    T *p;
    explicit Holder(T *ptr) : p(ptr) {}
    ~Holder() { Destroy(p); }
    Holder(const Holder &) = delete;
    Holder &operator=(const Holder &) = delete;
};

using EqHolder = Holder<yieyu_eq31, yieyu_eq31_destroy>;
using VinylHolder = Holder<yieyu_vinyl, yieyu_vinyl_destroy>;
using SurroundHolder = Holder<yieyu_surround, yieyu_surround_destroy>;
using ReverbHolder = Holder<yieyu_reverb, yieyu_reverb_destroy>;
using ConvHolder = Holder<yieyu_conv, yieyu_conv_destroy>;
using HrtfHolder = Holder<yieyu_hrtf, yieyu_hrtf_destroy>;
using VocalHolder = Holder<yieyu_vocal, yieyu_vocal_destroy>;
using LoudnessHolder = Holder<yieyu_loudness, yieyu_loudness_destroy>;
using LosslessHolder = Holder<yieyu_lossless, yieyu_lossless_destroy>;
using MultibandHolder = Holder<yieyu_multiband, yieyu_multiband_destroy>;
using ExpanderHolder = Holder<yieyu_expander, yieyu_expander_destroy>;
using AirHolder = Holder<yieyu_air, yieyu_air_destroy>;
using HeadphoneEqHolder = Holder<yieyu_headphone_eq, yieyu_headphone_eq_destroy>;
using CrossfeedHolder = Holder<yieyu_crossfeed, yieyu_crossfeed_destroy>;
using Orbit8dHolder = Holder<yieyu_orbit8d, yieyu_orbit8d_destroy>;
using RestoreHolder = Holder<yieyu_restore, yieyu_restore_destroy>;

template <typename T>
std::shared_ptr<T> load_snapshot(const std::shared_ptr<T> &slot) {
    return std::atomic_load_explicit(&slot, std::memory_order_acquire);
}
template <typename T>
void store_snapshot(std::shared_ptr<T> &slot, std::shared_ptr<T> value) {
    std::atomic_store_explicit(&slot, std::move(value),
                               std::memory_order_release);
}

float clamp_finite(float v, float lo, float hi, float fallback) {
    if (!std::isfinite(v)) return fallback;
    return v < lo ? lo : (v > hi ? hi : v);
}

int normalize_fft_size(int requested) {
    if (requested <= 0) requested = 1024;
    int power = 64;
    while (power < requested && power < 8192) power <<= 1;
    return power;
}

}  // namespace

struct yieyu_session {
    int sample_rate = 0;
    int channels = 1;
    int fft_size = 1024;
    int bin_count = 0;

    /* SPSC 环：atomic 样本 + release/acquire 发布 written */
    std::vector<std::atomic<int16_t>> ring;
    int ring_capacity = 0;
    /* 立体声抽头环（相位分析仪）：与单声道频谱环同容量同 written 计数，
     * 写效果后输出（分析仪看的是实际听到的声场，8D/环绕都在里面） */
    std::vector<std::atomic<int16_t>> ring_stereo;
    unsigned long long analyzed_stereo = 0; /* analyze_mutex 保护 */
    std::vector<int16_t> stereo_block;
    std::atomic<unsigned long long> written{0};
    unsigned long long analyzed = 0; /* analyze_mutex 保护 */
    std::mutex analyze_mutex;
    std::vector<int16_t> fft_block;

    /* 效果内核快照（原子发布，引用计数延迟回收） */
    std::shared_ptr<VinylHolder> vinyl;
    std::shared_ptr<SurroundHolder> surround;
    std::shared_ptr<ReverbHolder> reverb;
    std::shared_ptr<ConvHolder> conv;
    std::shared_ptr<HrtfHolder> hrtf;
    std::shared_ptr<EqHolder> eq;
    /* 第一波内核：响度/假无损随会话常驻（只测量，原始输入喂入）；
     * 人声首次启用才建，建后常驻到会话销毁（见 audio_engine.h 延迟取舍） */
    std::shared_ptr<VocalHolder> vocal;
    std::shared_ptr<LoudnessHolder> loudness;
    std::shared_ptr<LosslessHolder> lossless;
    /* 第二波：多段压缩首次启用才建（同人声的按需建内核纪律） */
    std::shared_ptr<MultibandHolder> multiband;
    /* 扩展器首次启用才建（同多段压缩的按需建内核纪律） */
    std::shared_ptr<ExpanderHolder> expander;
    /* 空气感首次启用才建，建后常驻（关掉淡出后逐字节直通） */
    std::shared_ptr<AirHolder> air;
    /* 房间校正 EQ：第二个 EQ31 实例，首次启用才建、建后常驻 */
    std::shared_ptr<EqHolder> room_eq;
    /* 第二波：耳机校正/Crossfeed 首次启用才建，建后常驻（淡出后逐字节直通） */
    std::shared_ptr<HeadphoneEqHolder> headphone_eq;
    std::shared_ptr<CrossfeedHolder> crossfeed;
    /* 第三波：修复（去削波+降噪）首次启用才建，建后常驻（同人声 latch） */
    std::shared_ptr<RestoreHolder> restore;
    /* 8D 旋转首次启用才建，建后常驻（强度归零逐字节直通） */
    std::shared_ptr<Orbit8dHolder> orbit8d;

    /* 控制状态（原子） */
    std::atomic<int> dead{0};
    std::atomic<int> eq_enabled{0};
    std::atomic<int> vinyl_enabled{0};
    std::atomic<int> surround_mode{0};
    std::atomic<int> reverb_preset{0};
    std::atomic<int> conv_fade{0}; /* 1 = 卷积正在淡出到关（与 preset 解耦推进） */
    std::atomic<int> hrtf_enabled{0};
    /* 人声在本会话启用过即常驻（切回原唱仍走延迟线，模式切换无跳变） */
    std::atomic<int> vocal_latched{0};
    std::atomic<int> multiband_enabled{0};
    std::atomic<int> expander_enabled{0};
    std::atomic<int> air_enabled{0};
    std::atomic<int> air_latched{0};
    std::atomic<int> room_eq_latched{0};
    std::atomic<int> headphone_latched{0};
    std::atomic<int> crossfeed_latched{0};
    std::atomic<int> restore_latched{0};
    std::atomic<int> orbit8d_latched{0};
    std::atomic<float> reverb_wet{0.35f};
    std::atomic<float> reverb_dry{1.0f};
    std::atomic<float> reverb_wet_gain{0.0f};
    std::atomic<int> reverb_mix_set{0};

    std::mutex control_mutex; /* 串行化 set_* /load_ir/destroy，音频线程不取 */

    /* out==nullptr 时推进卷积淡出用的静音 scratch（create 时预分配） */
    std::vector<int16_t> silence;

    /* 处理耗时统计（原子，音频线程写、UI 线程读） */
    std::atomic<unsigned long long> blocks{0};
    std::atomic<unsigned long long> last_ns{0};
    std::atomic<unsigned long long> max_ns{0};
    std::atomic<unsigned long long> total_ns{0};
    std::atomic<long long> over_budget{0};
    std::atomic<double> budget_ns{0.0};
};

namespace {

std::mutex g_registry_mutex;
std::unordered_map<yieyu_session *, std::shared_ptr<yieyu_session>> g_registry;

/* 按指针值查表拿强引用；查不到（已销毁/非法）返回空，绝不解引用裸指针 */
std::shared_ptr<yieyu_session> acquire(yieyu_session *raw) {
    if (raw == nullptr) return nullptr;
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    auto it = g_registry.find(raw);
    if (it == g_registry.end()) return nullptr;
    return it->second;
}

}  // namespace

extern "C" yieyu_session *yieyu_session_create(int sample_rate, int channels,
                                               int fft_size, int bin_count) {
    /* 条目 26：rate/channels 封顶，不支持直接返回 NULL 让上层如实报错，
     * 不再让 channels>8 在内核里失败被吞、UI 假开。 */
    if (sample_rate < 8000 || sample_rate > 192000) return nullptr;
    if (channels < 1 || channels > 8) return nullptr;
    if (bin_count < 1 || bin_count > 8192) return nullptr;

    std::shared_ptr<yieyu_session> session;
    try {
        session = std::make_shared<yieyu_session>();
        session->sample_rate = sample_rate;
        session->channels = channels;
        session->fft_size = normalize_fft_size(fft_size);
        session->bin_count = bin_count;

        int capacity = YIEYU_SESSION_RING_CAPACITY;
        if (capacity < session->fft_size * 2) capacity = session->fft_size * 2;
        session->ring_capacity = capacity;
        session->ring = std::vector<std::atomic<int16_t>>((size_t) capacity);
        for (auto &slot : session->ring) slot.store(0, std::memory_order_relaxed);
        session->fft_block.assign((size_t) session->fft_size, 0);
        session->ring_stereo =
            std::vector<std::atomic<int16_t>>((size_t) capacity * 2);
        for (auto &slot : session->ring_stereo) {
            slot.store(0, std::memory_order_relaxed);
        }
        session->stereo_block.assign((size_t) session->fft_size * 2, 0);
        session->silence.assign(8192, 0);

        /* 分析内核随会话建：建不起来只让对应快照报不可用，不挡播放。
         * 采样率/声道随会话，格式变了上层重建会话，这里不做热切换。 */
        if (yieyu_loudness *created =
                yieyu_loudness_create(sample_rate, channels)) {
            try {
                session->loudness = std::make_shared<LoudnessHolder>(created);
            } catch (...) {
                yieyu_loudness_destroy(created);
            }
        }
        if (yieyu_lossless *created = yieyu_lossless_create(sample_rate)) {
            try {
                session->lossless = std::make_shared<LosslessHolder>(created);
            } catch (...) {
                yieyu_lossless_destroy(created);
            }
        }

    } catch (...) {
        return nullptr;
    }

    yieyu_session *raw = session.get();
    try {
        std::lock_guard<std::mutex> lock(g_registry_mutex);
        g_registry.emplace(raw, session);
    } catch (...) {
        return nullptr;
    }
    return raw;
}

extern "C" void yieyu_session_destroy(yieyu_session *raw) {
    std::shared_ptr<yieyu_session> session;
    {
        std::lock_guard<std::mutex> lock(g_registry_mutex);
        auto it = g_registry.find(raw);
        if (it == g_registry.end()) return; /* 已销毁/非法：安全无操作 */
        session = it->second;
        g_registry.erase(it);
    }
    /* 摘表后新调用查不到；正在执行的调用靠 shared_ptr 延迟回收。
     * 这里只标记 dead 并清空快照，不直接 delete 任何内核。 */
    std::lock_guard<std::mutex> lock(session->control_mutex);
    session->dead.store(1);
    session->eq_enabled.store(0);
    session->vinyl_enabled.store(0);
    session->surround_mode.store(0);
    session->reverb_preset.store(0);
    session->conv_fade.store(0);
    session->hrtf_enabled.store(0);
    session->vocal_latched.store(0);
    session->multiband_enabled.store(0);
    session->expander_enabled.store(0);
    session->air_enabled.store(0);
    session->air_latched.store(0);
    session->room_eq_latched.store(0);
    session->headphone_latched.store(0);
    session->crossfeed_latched.store(0);
    session->restore_latched.store(0);
    session->orbit8d_latched.store(0);
    store_snapshot(session->eq, std::shared_ptr<EqHolder>());
    store_snapshot(session->vinyl, std::shared_ptr<VinylHolder>());
    store_snapshot(session->surround, std::shared_ptr<SurroundHolder>());
    store_snapshot(session->reverb, std::shared_ptr<ReverbHolder>());
    store_snapshot(session->conv, std::shared_ptr<ConvHolder>());
    store_snapshot(session->hrtf, std::shared_ptr<HrtfHolder>());
    store_snapshot(session->vocal, std::shared_ptr<VocalHolder>());
    store_snapshot(session->loudness, std::shared_ptr<LoudnessHolder>());
    store_snapshot(session->lossless, std::shared_ptr<LosslessHolder>());
    store_snapshot(session->multiband, std::shared_ptr<MultibandHolder>());
    store_snapshot(session->expander, std::shared_ptr<ExpanderHolder>());
    store_snapshot(session->air, std::shared_ptr<AirHolder>());
    store_snapshot(session->room_eq, std::shared_ptr<EqHolder>());
    store_snapshot(session->headphone_eq, std::shared_ptr<HeadphoneEqHolder>());
    store_snapshot(session->crossfeed, std::shared_ptr<CrossfeedHolder>());
    store_snapshot(session->restore, std::shared_ptr<RestoreHolder>());
    store_snapshot(session->orbit8d, std::shared_ptr<Orbit8dHolder>());
}

extern "C" int yieyu_process_block(yieyu_session *raw,
                                    const int16_t *in, int sample_count,
                                    int16_t *out,
                                    float gain, int apply_gain,
                                    yieyu_block_stats *stats) {
    if (stats != nullptr) {
        stats->peak = 0.0f;
        stats->rms = 0.0f;
        stats->silent = 1;
        stats->samples = 0;
    }
    auto session = acquire(raw);
    /* 失败必须如实返回 0：out 没写过，调用方靠返回值回退直传 */
    if (!session || in == nullptr || sample_count <= 0) return 0;
    if (session->dead.load() != 0) return 0;

    struct timespec ts_start;
    clock_gettime(CLOCK_MONOTONIC, &ts_start);

    const int channels = session->channels;
    const int frames = sample_count / channels;

    /* 分析喂原始输入 in（增益/效果之前）：自己施加的增益/EQ 不能把
     * 响度测量与假无损判决带偏。只测量不改样本，out==nullptr 也喂。 */
    if (frames > 0) {
        if (auto loudness = load_snapshot(session->loudness)) {
            yieyu_loudness_feed_i16(loudness->p, in, frames);
        }
        if (channels <= 2) {
            if (auto lossless = load_snapshot(session->lossless)) {
                yieyu_lossless_feed_i16(lossless->p, in, frames, channels);
            }
        }
    }

    if (out != nullptr) {
        std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
        if (apply_gain != 0) {
            /* 条目 13：NaN/Inf/0/负增益回退 1.0，不整块静音。
             * 静音请用 apply_gain=0 之外的音量通路，不要传 gain=0。 */
            const float safe_gain =
                (std::isfinite(gain) && gain > 0.0f) ? gain : 1.0f;
            if (safe_gain > 1.0f) {
                yieyu_apply_gain_soft(out, sample_count, safe_gain);
            } else if (safe_gain < 1.0f) {
                yieyu_apply_gain(out, sample_count, safe_gain);
            }
        }

        /* 修复在增益后、人声前：源信号先修好再分离/染色。未启用过
         * 不调用（零延迟）；启用过常驻调用保状态（取舍见 audio_engine.h）。 */
        if (session->restore_latched.load() != 0) {
            if (auto restore = load_snapshot(session->restore)) {
                yieyu_restore_process_i16(restore->p, out, out, sample_count);
            }
        }
        /* 人声在增益后、味精/EQ 前：先分离再染色。未启用过不调用
         * （零延迟）；启用过常驻调用保状态（取舍见 audio_engine.h）。 */
        if (session->vocal_latched.load() != 0) {
            if (auto vocal = load_snapshot(session->vocal)) {
                yieyu_vocal_process_i16(vocal->p, out, out, sample_count);
            }
        }
        if (session->vinyl_enabled.load() != 0) {
            if (auto vinyl = load_snapshot(session->vinyl)) {
                yieyu_vinyl_process_i16(vinyl->p, out, out, sample_count);
            }
        }
        if (session->eq_enabled.load() != 0) {
            if (auto eq = load_snapshot(session->eq)) {
                yieyu_eq31_process_i16(eq->p, out, out, sample_count);
            }
        }
        /* 扩展器在 EQ 后、多段压缩前：先扩展再压缩（向下先压底噪、向上峰值由多段压缩限幅兜底，
         * 取舍见 audio_engine.h）。关闭时完全不调用（逐字节直通）。 */
        if (session->expander_enabled.load() != 0) {
            if (auto expander = load_snapshot(session->expander)) {
                yieyu_expander_process_i16(expander->p, out, out,
                                           sample_count);
            }
        }
        /* 多段压缩+激励在 EQ 后、混响前：动态整形完再喂空间效果，
         * 混响尾巴不被压缩器泵动。关闭时完全不调用（逐字节直通）。 */
        if (session->multiband_enabled.load() != 0) {
            if (auto multiband = load_snapshot(session->multiband)) {
                yieyu_multiband_process_i16(multiband->p, out, out,
                                            sample_count);
            }
        }

        /* 空气感在多段压缩后、混响前：谐波先生成再喂空间效果；启用过常驻调用，
         * 关掉后内核淡出到逐字节直通，开关无硬切咔哒。 */
        if (session->air_latched.load() != 0) {
            if (auto air = load_snapshot(session->air)) {
                yieyu_air_process_i16(air->p, out, out, sample_count);
            }
        }

        /* 混响：fade 与 preset 解耦（条目 33）。preset 已置 0 时只要
         * conv_fade 还在，就继续喂卷积直到湿声淡完，状态机不会卡死。 */
        {
            const int preset = session->reverb_preset.load();
            const int fading = session->conv_fade.load();
            auto conv = load_snapshot(session->conv);
            const bool conv_ready =
                conv && yieyu_conv_ready(conv->p) != 0;
            if ((preset != 0 || fading != 0) && conv_ready) {
                yieyu_conv_process_i16(conv->p, out, out, sample_count);
                if (fading != 0 && yieyu_conv_enabled(conv->p) == 0) {
                    session->conv_fade.store(0);
                }
            } else if (preset != 0) {
                if (auto reverb = load_snapshot(session->reverb)) {
                    yieyu_reverb_process_i16(reverb->p, out, out, sample_count);
                }
                if (fading != 0) session->conv_fade.store(0);
            } else if (fading != 0) {
                session->conv_fade.store(0); /* 无卷积可淡，直接收尾 */
            }
        }

        if (auto surround = load_snapshot(session->surround)) {
            /* 关闭后权重衰减完之前仍要处理（内核自己判定 active） */
            yieyu_surround_process_i16(surround->p, out, out, sample_count);
        }
        if (session->hrtf_enabled.load() != 0) {
            if (auto hrtf = load_snapshot(session->hrtf)) {
                yieyu_hrtf_process_i16(hrtf->p, out, out, sample_count);
            }
        }
        /* 8D 旋转在环绕/HRTF 后、耳机端修正前：它自己完成空间化，之后只剩串音/校正这类耳机端修正。启用过常驻，
         * 关掉后强度平滑归零逐字节直通。 */
        if (session->orbit8d_latched.load() != 0) {
            if (auto orbit8d = load_snapshot(session->orbit8d)) {
                yieyu_orbit8d_process_i16(orbit8d->p, out, out, sample_count);
            }
        }
        /* 耳机端修正放链尾：Crossfeed 收窄低频声像，耳机校正最后校正频响。启用过即常驻调用，关掉后内核淡出到逐字节直通，
         * 开关切换只有平滑过渡、没有硬切咔哒。 */
        if (session->crossfeed_latched.load() != 0) {
            if (auto crossfeed = load_snapshot(session->crossfeed)) {
                yieyu_crossfeed_process_i16(crossfeed->p, out, out, sample_count);
            }
        }
        if (session->headphone_latched.load() != 0) {
            if (auto headphone_eq = load_snapshot(session->headphone_eq)) {
                yieyu_headphone_eq_process_i16(headphone_eq->p, out, out,
                                               sample_count);
            }
        }
        /* 房间校正放链尾：作用于最终送进房间的全部声音（混响尾巴
         * 也在内）。启用过常驻调用，关闭时内核淡出后逐字节直通。 */
        if (session->room_eq_latched.load() != 0) {
            if (auto room_eq = load_snapshot(session->room_eq)) {
                yieyu_eq31_process_i16(room_eq->p, out, out, sample_count);
            }
        }
    } else if (session->conv_fade.load() != 0) {
        /* 只分析不输出时也要推进淡出，否则暂停/抽头模式下 fade 永不完成。
         * 用预分配静音块喂卷积，湿声尾巴按真实块长衰减。 */
        if (auto conv = load_snapshot(session->conv)) {
            if (yieyu_conv_ready(conv->p) != 0) {
                int remaining = frames * channels;
                const int chunk_cap =
                    (int) session->silence.size() -
                    ((int) session->silence.size() % channels);
                while (remaining > 0) {
                    const int chunk =
                        remaining < chunk_cap ? remaining : chunk_cap;
                    yieyu_conv_process_i16(conv->p, session->silence.data(),
                                           session->silence.data(), chunk);
                    remaining -= chunk;
                }
                if (yieyu_conv_enabled(conv->p) == 0) {
                    session->conv_fade.store(0);
                }
            } else {
                session->conv_fade.store(0);
            }
        } else {
            session->conv_fade.store(0);
        }
    }

    /* 统计 + SPSC 环形缓冲（原始输入） */
    const int capacity = session->ring_capacity;
    if (capacity > 0 && frames > 0) {
        long long peak = 0;
        double energy = 0.0;
        int nonzero = 0;
        const unsigned long long base =
            session->written.load(std::memory_order_relaxed);
        for (int frame = 0; frame < frames; ++frame) {
            const int base_idx = frame * channels;
            long mix = 0;
            for (int channel = 0; channel < channels; ++channel) {
                const int16_t value = in[base_idx + channel];
                const long magnitude =
                    value < 0 ? -static_cast<long>(value)
                              : static_cast<long>(value);
                if (magnitude > peak) peak = magnitude;
                if (value != 0) nonzero = 1;
                mix += value;
            }
            mix /= channels;
            energy += static_cast<double>(mix) * static_cast<double>(mix);
            const size_t slot =
                (size_t) ((base + (unsigned long long) frame) %
                          (unsigned long long) capacity);
            session->ring[slot].store(static_cast<int16_t>(mix),
                                      std::memory_order_relaxed);
            /* 立体声环写效果后输出（out 为空时写原始输入）；
             * 单声道素材右声道镜像左声道，分析仪如实显示单声道 */
            const int16_t *heard = out != nullptr ? out : in;
            const int16_t heard_l = heard[base_idx];
            const int16_t heard_r =
                channels >= 2 ? heard[base_idx + 1] : heard_l;
            session->ring_stereo[slot * 2].store(
                heard_l, std::memory_order_relaxed);
            session->ring_stereo[slot * 2 + 1].store(
                heard_r, std::memory_order_relaxed);
        }
        session->written.store(base + (unsigned long long) frames,
                               std::memory_order_release);

        if (stats != nullptr) {
            stats->samples = sample_count;
            stats->peak = static_cast<float>(static_cast<double>(peak) / 32768.0);
            stats->rms = static_cast<float>(
                std::sqrt(energy / static_cast<double>(frames)) / 32768.0);
            stats->silent = nonzero != 0 ? 0 : 1;
        }
    }

    struct timespec ts_end;
    clock_gettime(CLOCK_MONOTONIC, &ts_end);
    const long long elapsed_signed =
        (long long) (ts_end.tv_sec - ts_start.tv_sec) * 1000000000LL +
        (long long) (ts_end.tv_nsec - ts_start.tv_nsec);
    const unsigned long long elapsed_ns =
        elapsed_signed > 0 ? (unsigned long long) elapsed_signed : 0;
    session->blocks.fetch_add(1, std::memory_order_relaxed);
    session->last_ns.store(elapsed_ns, std::memory_order_relaxed);
    session->total_ns.fetch_add(elapsed_ns, std::memory_order_relaxed);
    unsigned long long prev_max =
        session->max_ns.load(std::memory_order_relaxed);
    while (elapsed_ns > prev_max &&
           !session->max_ns.compare_exchange_weak(
               prev_max, elapsed_ns, std::memory_order_relaxed)) {
    }
    const double block_ns =
        (double) frames * 1e9 / (double) session->sample_rate;
    session->budget_ns.store(block_ns * 0.5, std::memory_order_relaxed);
    if (block_ns > 0.0 && (double) elapsed_ns > block_ns * 0.5) {
        session->over_budget.fetch_add(1, std::memory_order_relaxed);
    }
    return 1;
}

extern "C" void yieyu_session_get_timing(yieyu_session *raw,
                                         yieyu_process_timing *out) {
    if (out == nullptr) return;
    auto session = acquire(raw);
    if (!session) {
        std::memset(out, 0, sizeof(*out));
        return;
    }
    out->blocks = session->blocks.load(std::memory_order_relaxed);
    out->last_ns = session->last_ns.load(std::memory_order_relaxed);
    out->max_ns = session->max_ns.load(std::memory_order_relaxed);
    out->total_ns = session->total_ns.load(std::memory_order_relaxed);
    out->over_budget = session->over_budget.load(std::memory_order_relaxed);
    out->budget_ns = session->budget_ns.load(std::memory_order_relaxed);
}

extern "C" int yieyu_analyze_bins(yieyu_session *raw, float *out_bins,
                                  int max_bins) {
    if (out_bins == nullptr || max_bins <= 0) return 0;
    /* 尾部先清零：返回 0 或部分 bin 时不残留上一帧旧值（条目 41） */
    for (int i = 0; i < max_bins; ++i) out_bins[i] = 0.0f;
    auto session = acquire(raw);
    if (!session || session->dead.load() != 0) return 0;

    std::lock_guard<std::mutex> lock(session->analyze_mutex);
    const unsigned long long written =
        session->written.load(std::memory_order_acquire);
    if (written == session->analyzed) return 0;
    const int need = session->fft_size;
    if (written < (unsigned long long) need) {
        session->analyzed = written;
        return 0;
    }
    const int capacity = session->ring_capacity;
    const unsigned long long start = written - (unsigned long long) need;
    for (int i = 0; i < need; ++i) {
        const size_t slot =
            (size_t) ((start + (unsigned long long) i) %
                      (unsigned long long) capacity);
        session->fft_block[(size_t) i] =
            session->ring[slot].load(std::memory_order_relaxed);
    }
    /* 生产者已套圈覆盖窗口：这一帧数据不可信，丢弃 */
    const unsigned long long written_after =
        session->written.load(std::memory_order_acquire);
    if (written_after - start > (unsigned long long) capacity) {
        session->analyzed = written_after;
        return 0;
    }
    session->analyzed = written;
    const int bins =
        max_bins < session->bin_count ? max_bins : session->bin_count;
    return yieyu_spectrum_pcm16(session->fft_block.data(), need, 1, need,
                                out_bins, bins);
}

extern "C" void yieyu_session_set_eq(yieyu_session *raw, int enabled, int bands,
                                     const float *gains_db, int count) {
    auto session = acquire(raw);
    if (!session) return;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return;

    if (enabled == 0 || bands == 0) {
        session->eq_enabled.store(0);
        if (auto eq = load_snapshot(session->eq)) {
            yieyu_eq31_set_enabled(eq->p, 0);
        }
        return;
    }

    auto eq = load_snapshot(session->eq);
    bool fresh = false;
    if (!eq) {
        yieyu_eq31 *created =
            yieyu_eq31_create(session->sample_rate, session->channels);
        if (created == nullptr) {
            session->eq_enabled.store(0);
            return;
        }
        try {
            eq = std::make_shared<EqHolder>(created);
        } catch (...) {
            yieyu_eq31_destroy(created);
            session->eq_enabled.store(0);
            return;
        }
        fresh = true;
    }

    /* 10 段路径：bands==10 或增益表恰好 10 个都走十段链路（条目 9） */
    if (bands == 10 || count == 10) {
        float table[10] = {0.0f};
        if (gains_db != nullptr) {
            const int limit = count < 10 ? count : 10;
            for (int i = 0; i < limit; ++i) table[i] = gains_db[i];
        }
        yieyu_eq31_set_gains10(eq->p, table, 10);
        yieyu_eq31_set_bands(eq->p, 10);
    } else {
        float table[31] = {0.0f};
        if (gains_db != nullptr && count > 0) {
            const int limit = count < 31 ? count : 31;
            for (int i = 0; i < limit; ++i) table[i] = gains_db[i];
        }
        yieyu_eq31_set_gains31(eq->p, table, 31);
        yieyu_eq31_set_bands(eq->p, 31);
    }
    yieyu_eq31_set_headroom(eq->p, 1);
    yieyu_eq31_set_enabled(eq->p, 1);
    if (fresh) store_snapshot(session->eq, eq); /* 配置完才发布 */
    session->eq_enabled.store(1);
}

extern "C" void yieyu_session_set_vinyl(yieyu_session *raw, int enabled,
                                        float amount, int tube, int noise,
                                        int wow, int lpf) {
    auto session = acquire(raw);
    if (!session) return;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return;

    if (enabled == 0) {
        session->vinyl_enabled.store(0);
        if (auto vinyl = load_snapshot(session->vinyl)) {
            yieyu_vinyl_set_enabled(vinyl->p, 0);
        }
        return;
    }
    auto vinyl = load_snapshot(session->vinyl);
    bool fresh = false;
    if (!vinyl) {
        yieyu_vinyl *created =
            yieyu_vinyl_create(session->sample_rate, session->channels);
        if (created == nullptr) {
            session->vinyl_enabled.store(0);
            return;
        }
        try {
            vinyl = std::make_shared<VinylHolder>(created);
        } catch (...) {
            yieyu_vinyl_destroy(created);
            session->vinyl_enabled.store(0);
            return;
        }
        fresh = true;
    }
    yieyu_vinyl_set_amount(vinyl->p, clamp_finite(amount, 0.0f, 1.0f, 0.0f));
    yieyu_vinyl_set_tube(vinyl->p, tube);
    yieyu_vinyl_set_noise(vinyl->p, noise);
    yieyu_vinyl_set_wow(vinyl->p, wow);
    yieyu_vinyl_set_quality(vinyl->p, 1);
    yieyu_vinyl_set_lpf(vinyl->p, lpf);
    yieyu_vinyl_set_enabled(vinyl->p, 1);
    if (fresh) store_snapshot(session->vinyl, vinyl);
    session->vinyl_enabled.store(1);
}

extern "C" void yieyu_session_set_reverb(yieyu_session *raw, int preset,
                                         float wet) {
    auto session = acquire(raw);
    if (!session) return;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return;

    if (preset <= 0) {
        /* preset 立即置 0，卷积淡出由 conv_fade 独立推进（条目 33） */
        session->reverb_preset.store(0);
        auto conv = load_snapshot(session->conv);
        if (conv && yieyu_conv_ready(conv->p) != 0) {
            yieyu_conv_set_enabled(conv->p, 0);
            session->conv_fade.store(1);
        } else {
            session->conv_fade.store(0);
        }
        if (auto reverb = load_snapshot(session->reverb)) {
            yieyu_reverb_set_enabled(reverb->p, 0);
        }
        return;
    }

    const float safe_wet = clamp_finite(wet, 0.0f, 1.0f, 0.0f);
    session->conv_fade.store(0);

    auto reverb = load_snapshot(session->reverb);
    bool fresh = false;
    if (!reverb) {
        yieyu_reverb *created =
            yieyu_reverb_create(session->sample_rate, session->channels);
        if (created != nullptr) {
            try {
                reverb = std::make_shared<ReverbHolder>(created);
                fresh = true;
            } catch (...) {
                yieyu_reverb_destroy(created);
            }
        }
    }
    auto conv = load_snapshot(session->conv);
    const bool conv_ready = conv && yieyu_conv_ready(conv->p) != 0;
    if (!reverb && !conv_ready) {
        session->reverb_preset.store(0); /* 两条路都建不起来：如实关 */
        return;
    }
    if (reverb) {
        yieyu_reverb_set_preset(reverb->p, preset);
        yieyu_reverb_set_wet(reverb->p, safe_wet);
        yieyu_reverb_set_enabled(reverb->p, 1);
        if (fresh) store_snapshot(session->reverb, reverb);
    }
    session->reverb_wet.store(safe_wet);
    session->reverb_preset.store(preset);
    if (conv) {
        yieyu_conv_set_wet(conv->p, safe_wet);
        if (session->reverb_mix_set.load() != 0) {
            yieyu_conv_set_mix(conv->p, session->reverb_dry.load(),
                               session->reverb_wet_gain.load());
        }
        if (conv_ready) yieyu_conv_set_enabled(conv->p, 1);
    }
}

extern "C" void yieyu_session_set_reverb_mix(yieyu_session *raw, float dry,
                                             float wet_gain) {
    auto session = acquire(raw);
    if (!session) return;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return;
    const float safe_dry = clamp_finite(dry, 0.0f, 2.0f, 1.0f);
    const float safe_wet = clamp_finite(wet_gain, 0.0f, 3.0f, 0.0f);
    session->reverb_dry.store(safe_dry);
    session->reverb_wet_gain.store(safe_wet);
    session->reverb_mix_set.store(1);
    if (auto conv = load_snapshot(session->conv)) {
        yieyu_conv_set_mix(conv->p, safe_dry, safe_wet);
    }
}

extern "C" int yieyu_session_load_ir(yieyu_session *raw,
                                     const unsigned char *bytes, int size) {
    if (bytes == nullptr || size <= 0) return 0;
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    const int preset = session->reverb_preset.load();
    auto conv = load_snapshot(session->conv);
    if (!conv) {
        /* session 外建好 + 装载成功才发布；失败不留半成品（条目 4/21）。channels>2 时
         * conv_create 返回 NULL（立体声卷积不支持多声道，不再钳成 2 声道错位），上层回退算法混响。 */
        yieyu_conv *created =
            yieyu_conv_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0;
        std::shared_ptr<ConvHolder> holder;
        try {
            holder = std::make_shared<ConvHolder>(created);
        } catch (...) {
            yieyu_conv_destroy(created);
            return 0;
        }
        if (yieyu_conv_load_wav(holder->p, bytes, size) == 0) return 0;
        yieyu_conv_set_wet(holder->p, session->reverb_wet.load());
        if (session->reverb_mix_set.load() != 0) {
            yieyu_conv_set_mix(holder->p, session->reverb_dry.load(),
                               session->reverb_wet_gain.load());
        }
        /* preset=0 时不 enable（条目 33） */
        yieyu_conv_set_enabled(holder->p, preset != 0 ? 1 : 0);
        store_snapshot(session->conv, holder);
        session->conv_fade.store(0);
        return 1;
    }

    /* 已有 conv：abi 层建新核原子替换，失败保留旧 IR，音频线程不停 */
    if (yieyu_conv_load_wav(conv->p, bytes, size) == 0) return 0;
    yieyu_conv_set_wet(conv->p, session->reverb_wet.load());
    if (session->reverb_mix_set.load() != 0) {
        yieyu_conv_set_mix(conv->p, session->reverb_dry.load(),
                           session->reverb_wet_gain.load());
    }
    yieyu_conv_set_enabled(conv->p, preset != 0 ? 1 : 0);
    session->conv_fade.store(0); /* load 清残留 fade */
    return 1;
}

extern "C" int yieyu_session_ir_ready(yieyu_session *raw) {
    auto session = acquire(raw);
    if (!session) return 0;
    auto conv = load_snapshot(session->conv);
    return conv ? yieyu_conv_ready(conv->p) : 0;
}

extern "C" void yieyu_session_conv_debug(yieyu_session *raw, int *out,
                                         int count) {
    if (out == nullptr || count <= 0) return;
    auto session = acquire(raw);
    auto conv = session ? load_snapshot(session->conv)
                        : std::shared_ptr<ConvHolder>();
    if (!conv) {
        for (int i = 0; i < count && i < 10; ++i) out[i] = 0;
        return;
    }
    yieyu_conv_debug(conv->p, out, count);
}

extern "C" int yieyu_session_reverb_preset(yieyu_session *raw) {
    auto session = acquire(raw);
    return session ? session->reverb_preset.load() : 0;
}

extern "C" void yieyu_session_set_surround(yieyu_session *raw, int mode,
                                           float amount, float speed) {
    auto session = acquire(raw);
    if (!session) return;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return;

    if (mode <= 0) {
        session->surround_mode.store(0);
        if (auto surround = load_snapshot(session->surround)) {
            yieyu_surround_set_mode(surround->p, 0);
            yieyu_surround_set_enabled(surround->p, 0);
        }
        return;
    }
    auto surround = load_snapshot(session->surround);
    bool fresh = false;
    if (!surround) {
        yieyu_surround *created =
            yieyu_surround_create(session->sample_rate, session->channels);
        if (created == nullptr) {
            session->surround_mode.store(0);
            return;
        }
        try {
            surround = std::make_shared<SurroundHolder>(created);
        } catch (...) {
            yieyu_surround_destroy(created);
            session->surround_mode.store(0);
            return;
        }
        fresh = true;
    }
    yieyu_surround_set_mode(surround->p, mode);
    yieyu_surround_set_amount(surround->p,
                              clamp_finite(amount, 0.0f, 1.0f, 0.0f));
    yieyu_surround_set_speed(surround->p,
                             clamp_finite(speed, 0.02f, 0.60f, 0.02f));
    yieyu_surround_set_enabled(surround->p, 1);
    if (fresh) store_snapshot(session->surround, surround);
    session->surround_mode.store(mode);
}

extern "C" int yieyu_session_surround_mode(yieyu_session *raw) {
    auto session = acquire(raw);
    return session ? session->surround_mode.load() : 0;
}

extern "C" int yieyu_session_set_hrtf(yieyu_session *raw, int on) {
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    if (on == 0) {
        session->hrtf_enabled.store(0);
        if (auto hrtf = load_snapshot(session->hrtf)) {
            yieyu_hrtf_set_enabled(hrtf->p, 0);
        }
        return 1;
    }
    if (session->channels != 2) return 0;
    auto hrtf = load_snapshot(session->hrtf);
    bool fresh = false;
    if (!hrtf) {
        yieyu_hrtf *created =
            yieyu_hrtf_create(session->sample_rate, session->channels);
        if (created == nullptr) {
            session->hrtf_enabled.store(0);
            return 0; /* 没 SDK：如实不可用 */
        }
        try {
            hrtf = std::make_shared<HrtfHolder>(created);
        } catch (...) {
            yieyu_hrtf_destroy(created);
            session->hrtf_enabled.store(0);
            return 0;
        }
        fresh = true;
    }
    yieyu_hrtf_set_enabled(hrtf->p, 1);
    if (fresh) store_snapshot(session->hrtf, hrtf);
    session->hrtf_enabled.store(1);
    return 1;
}

extern "C" void yieyu_session_set_hrtf_listener(yieyu_session *raw,
                                                const float *values) {
    if (values == nullptr) return;
    auto session = acquire(raw);
    if (!session) return;
    auto hrtf = load_snapshot(session->hrtf);
    if (!hrtf) return;
    float sanitized[9];
    for (int i = 0; i < 9; ++i) {
        sanitized[i] = std::isfinite(values[i]) ? values[i] : 0.0f;
    }
    yieyu_hrtf_set_listener(hrtf->p, sanitized);
}

extern "C" int yieyu_session_hrtf_ready(yieyu_session *raw) {
    auto session = acquire(raw);
    if (!session) return 0;
    auto hrtf = load_snapshot(session->hrtf);
    return hrtf ? yieyu_hrtf_ready(hrtf->p) : 0;
}

extern "C" void yieyu_session_hrtf_debug(yieyu_session *raw, int *out,
                                         int count) {
    if (out == nullptr || count <= 0) return;
    auto session = acquire(raw);
    auto hrtf = session ? load_snapshot(session->hrtf)
                        : std::shared_ptr<HrtfHolder>();
    if (!hrtf) {
        for (int i = 0; i < count && i < 4; ++i) out[i] = 0;
        return;
    }
    yieyu_hrtf_debug(hrtf->p, out, count);
}

extern "C" int yieyu_session_eq_enabled(yieyu_session *raw) {
    auto session = acquire(raw);
    return (session && session->eq_enabled.load() != 0) ? 1 : 0;
}


extern "C" int yieyu_session_set_vocal(yieyu_session *raw, int mode,
                                       float strength) {
    if (mode < YIEYU_VOCAL_MODE_ORIGINAL ||
        mode > YIEYU_VOCAL_MODE_ENHANCE || !std::isfinite(strength)) {
        return 0;
    }
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    auto vocal = load_snapshot(session->vocal);
    if (!vocal) {
        if (mode == YIEYU_VOCAL_MODE_ORIGINAL) {
            /* 从未启用过就切原唱：不建内核、不引入延迟（默认路径零成本） */
            return 1;
        }
        yieyu_vocal *created =
            yieyu_vocal_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0; /* 建不起来如实失败，不假开 */
        try {
            vocal = std::make_shared<VocalHolder>(created);
        } catch (...) {
            yieyu_vocal_destroy(created);
            return 0;
        }
        /* 先配置再发布：音频线程看到的内核模式/强度已就位，
         * 且发布与 latch 同在 control_mutex 内，不会出现 latch=1 但无内核 */
        yieyu_vocal_set_strength(vocal->p,
                                 clamp_finite(strength, 0.0f, 1.0f, 1.0f));
        yieyu_vocal_set_mode(vocal->p, mode);
        store_snapshot(session->vocal, vocal);
        session->vocal_latched.store(1);
        return 1;
    }
    /* 已常驻：mode/strength 是内核原子量，切换只有增益平滑无跳变。
     * 切回原唱不摘 latch——延迟线保状态，flush 重建会话才回到零延迟。 */
    yieyu_vocal_set_strength(vocal->p,
                             clamp_finite(strength, 0.0f, 1.0f, 1.0f));
    yieyu_vocal_set_mode(vocal->p, mode);
    if (mode != YIEYU_VOCAL_MODE_ORIGINAL) session->vocal_latched.store(1);
    return 1;
}

extern "C" int yieyu_session_loudness_snapshot(
    yieyu_session *raw, yieyu_session_loudness *out) {
    if (out == nullptr) return 0;
    auto session = acquire(raw);
    if (!session || session->dead.load() != 0) return 0;
    auto loudness = load_snapshot(session->loudness);
    if (!loudness) return 0;
    yieyu_loudness_snapshot snap;
    if (yieyu_loudness_get_snapshot(loudness->p, &snap) == 0) return 0;
    out->momentary_lufs = snap.momentary_lufs;
    out->short_term_lufs = snap.short_term_lufs;
    out->integrated_lufs = snap.integrated_lufs;
    out->true_peak_dbtp = snap.true_peak_dbtp;
    out->sample_peak_dbfs = snap.sample_peak_dbfs;
    out->duration_seconds = snap.duration_seconds;
    out->frames = (unsigned long long) snap.frames;
    out->gated_blocks = (unsigned long long) snap.gated_blocks;
    return 1;
}

extern "C" int yieyu_session_lossless_report(
    yieyu_session *raw, yieyu_session_lossless *out) {
    if (out == nullptr) return 0;
    auto session = acquire(raw);
    if (!session || session->dead.load() != 0) return 0;
    auto lossless = load_snapshot(session->lossless);
    if (!lossless) return 0;
    yieyu_lossless_report report;
    /* 内核 get_report 返回的是 verdict 本身（0=未知是合法判决，不是失败），
     * holder/out 已校验非空，这里恒成功写入。 */
    yieyu_lossless_get_report(lossless->p, &report);
    out->cutoff_hz = report.cutoff_hz;
    out->drop_db = report.drop_db;
    out->confidence = report.confidence;
    out->verdict = report.verdict;
    out->analyzed_seconds = report.analyzed_seconds;
    return 1;
}

extern "C" void yieyu_session_reset_analysis(yieyu_session *raw) {
    auto session = acquire(raw);
    if (!session || session->dead.load() != 0) return;
    /* 内核 reset 只置待清标志（音频线程下块真清），这里不取 control_mutex：
     * 切歌/seek 高频调用不该与 set_* 串行排队，快照并发也安全。 */
    if (auto loudness = load_snapshot(session->loudness)) {
        yieyu_loudness_reset(loudness->p);
    }
    if (auto lossless = load_snapshot(session->lossless)) {
        yieyu_lossless_reset(lossless->p);
    }
}

extern "C" int yieyu_session_set_headphone_eq(yieyu_session *raw, int enabled,
                                              int profile, float strength) {
    if (profile < 0 || profile >= yieyu_headphone_eq_profile_count() ||
        !std::isfinite(strength)) {
        return 0;
    }
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    auto headphone_eq = load_snapshot(session->headphone_eq);
    if (!headphone_eq) {
        if (enabled == 0) return 1; /* 从未启用就关：不建内核，零成本 */
        yieyu_headphone_eq *created =
            yieyu_headphone_eq_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0; /* 建不起来如实失败，不假开 */
        try {
            headphone_eq = std::make_shared<HeadphoneEqHolder>(created);
        } catch (...) {
            yieyu_headphone_eq_destroy(created);
            return 0;
        }
        /* 先配置再发布：音频线程看到的内核参数已就位 */
        yieyu_headphone_eq_set_profile(headphone_eq->p, profile);
        yieyu_headphone_eq_set_strength(
            headphone_eq->p, clamp_finite(strength, 0.0f, 1.0f, 1.0f));
        yieyu_headphone_eq_set_enabled(headphone_eq->p, 1);
        store_snapshot(session->headphone_eq, headphone_eq);
        session->headphone_latched.store(1);
        return 1;
    }
    /* 已常驻：参数是内核原子量，换型号交叉淡变、开关干湿淡变。
     * 关掉不摘 latch——淡出完成后逐字节直通，flush 重建才摘。 */
    yieyu_headphone_eq_set_profile(headphone_eq->p, profile);
    yieyu_headphone_eq_set_strength(
        headphone_eq->p, clamp_finite(strength, 0.0f, 1.0f, 1.0f));
    yieyu_headphone_eq_set_enabled(headphone_eq->p, enabled);
    if (enabled != 0) session->headphone_latched.store(1);
    return 1;
}

extern "C" int yieyu_session_set_crossfeed(yieyu_session *raw, float strength) {
    if (!std::isfinite(strength)) return 0;
    const float safe_strength = clamp_finite(strength, 0.0f, 1.0f, 0.0f);
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    auto crossfeed = load_snapshot(session->crossfeed);
    if (!crossfeed) {
        if (safe_strength <= 0.0f) return 1; /* 从未启用就关：不建内核 */
        yieyu_crossfeed *created =
            yieyu_crossfeed_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0;
        try {
            crossfeed = std::make_shared<CrossfeedHolder>(created);
        } catch (...) {
            yieyu_crossfeed_destroy(created);
            return 0;
        }
        yieyu_crossfeed_set_strength(crossfeed->p, safe_strength);
        store_snapshot(session->crossfeed, crossfeed);
        session->crossfeed_latched.store(1);
        return 1;
    }
    yieyu_crossfeed_set_strength(crossfeed->p, safe_strength);
    if (safe_strength > 0.0f) session->crossfeed_latched.store(1);
    return 1;
}

extern "C" int yieyu_session_set_multiband(yieyu_session *raw, int enabled,
                                           const float *gain_db,
                                           const float *threshold_db,
                                           const float *ratio, float exciter) {
    if (gain_db == nullptr || threshold_db == nullptr || ratio == nullptr) {
        return 0;
    }
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    auto multiband = load_snapshot(session->multiband);
    if (!multiband) {
        if (enabled == 0) return 1; /* 从未启用就关：不建内核，零成本 */
        yieyu_multiband *created =
            yieyu_multiband_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0; /* 建不起来如实失败，不假开 */
        try {
            multiband = std::make_shared<MultibandHolder>(created);
        } catch (...) {
            yieyu_multiband_destroy(created);
            return 0;
        }
        /* 先配置再发布：参数被拒时不发布半成品，旧状态（无内核）保留 */
        if (yieyu_multiband_set_params(multiband->p, gain_db, threshold_db,
                                       ratio, exciter) == 0) {
            return 0;
        }
        yieyu_multiband_set_enabled(multiband->p, 1);
        store_snapshot(session->multiband, multiband);
        session->multiband_enabled.store(1);
        return 1;
    }
    /* 已有内核：参数整组校验通过才动开关（内核原子量，音频线程无锁读） */
    if (yieyu_multiband_set_params(multiband->p, gain_db, threshold_db, ratio,
                                   exciter) == 0) {
        return 0;
    }
    yieyu_multiband_set_enabled(multiband->p, enabled != 0 ? 1 : 0);
    session->multiband_enabled.store(enabled != 0 ? 1 : 0);
    return 1;
}

extern "C" int yieyu_session_multiband_enabled(yieyu_session *raw) {
    auto session = acquire(raw);
    return (session && session->multiband_enabled.load() != 0) ? 1 : 0;
}

extern "C" int yieyu_session_set_expander(yieyu_session *raw, int enabled,
                                          int mode, float threshold_db,
                                          float ratio, float attack_ms,
                                          float release_ms) {
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    auto expander = load_snapshot(session->expander);
    if (!expander) {
        if (enabled == 0) return 1; /* 从未启用就关：不建内核，零成本 */
        yieyu_expander *created =
            yieyu_expander_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0; /* 建不起来如实失败，不假开 */
        try {
            expander = std::make_shared<ExpanderHolder>(created);
        } catch (...) {
            yieyu_expander_destroy(created);
            return 0;
        }
        /* 先配置再发布：参数被拒时不发布半成品，旧状态（无内核）保留 */
        if (yieyu_expander_set_params(expander->p, mode, threshold_db, ratio,
                                      attack_ms, release_ms) == 0) {
            return 0;
        }
        yieyu_expander_set_enabled(expander->p, 1);
        store_snapshot(session->expander, expander);
        session->expander_enabled.store(1);
        return 1;
    }
    /* 已有内核：参数整组校验通过才动开关（内核原子量，音频线程无锁读） */
    if (yieyu_expander_set_params(expander->p, mode, threshold_db, ratio,
                                  attack_ms, release_ms) == 0) {
        return 0;
    }
    yieyu_expander_set_enabled(expander->p, enabled != 0 ? 1 : 0);
    session->expander_enabled.store(enabled != 0 ? 1 : 0);
    return 1;
}

extern "C" int yieyu_session_expander_enabled(yieyu_session *raw) {
    auto session = acquire(raw);
    return (session && session->expander_enabled.load() != 0) ? 1 : 0;
}

extern "C" int yieyu_session_set_air(yieyu_session *raw, int enabled,
                                     float amount) {
    if (!std::isfinite(amount)) return 0;
    const float safe_amount = clamp_finite(amount, 0.0f, 1.0f, 0.5f);
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    auto air = load_snapshot(session->air);
    if (!air) {
        if (enabled == 0) return 1; /* 从未启用就关：不建内核，零成本 */
        yieyu_air *created =
            yieyu_air_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0; /* 建不起来如实失败，不假开 */
        try {
            air = std::make_shared<AirHolder>(created);
        } catch (...) {
            yieyu_air_destroy(created);
            return 0;
        }
        if (yieyu_air_set_params(air->p, 1, safe_amount) == 0) return 0;
        store_snapshot(session->air, air);
        session->air_latched.store(1);
        session->air_enabled.store(1);
        return 1;
    }
    if (yieyu_air_set_params(air->p, enabled, safe_amount) == 0) return 0;
    if (enabled != 0) session->air_latched.store(1);
    session->air_enabled.store(enabled != 0 ? 1 : 0);
    return 1;
}

extern "C" int yieyu_session_air_enabled(yieyu_session *raw) {
    auto session = acquire(raw);
    return (session && session->air_enabled.load() != 0) ? 1 : 0;
}

extern "C" int yieyu_session_set_room_eq(yieyu_session *raw, int enabled,
                                         const float *gains_db, int count) {
    if (gains_db == nullptr || count <= 0) return 0;
    /* 校正增益钳在 -12..+6dB（防爆音限幅，与 RoomCorrection 一致）；
     * 非有限段按 0dB，不把脏值喂给内核 */
    float table[31] = {0.0f};
    const int limit = count < 31 ? count : 31;
    for (int i = 0; i < limit; ++i) {
        table[i] = clamp_finite(gains_db[i], -12.0f, 6.0f, 0.0f);
    }
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    auto room_eq = load_snapshot(session->room_eq);
    if (!room_eq) {
        if (enabled == 0) return 1; /* 从未启用就关：不建内核，零成本 */
        yieyu_eq31 *created =
            yieyu_eq31_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0; /* 建不起来如实失败，不假开 */
        try {
            room_eq = std::make_shared<EqHolder>(created);
        } catch (...) {
            yieyu_eq31_destroy(created);
            return 0;
        }
        yieyu_eq31_set_gains31(room_eq->p, table, 31);
        yieyu_eq31_set_bands(room_eq->p, 31);
        yieyu_eq31_set_headroom(room_eq->p, 1);
        yieyu_eq31_set_enabled(room_eq->p, 1);
        store_snapshot(session->room_eq, room_eq);
        session->room_eq_latched.store(1);
        return 1;
    }
    yieyu_eq31_set_gains31(room_eq->p, table, 31);
    yieyu_eq31_set_bands(room_eq->p, 31);
    yieyu_eq31_set_headroom(room_eq->p, 1);
    yieyu_eq31_set_enabled(room_eq->p, enabled != 0 ? 1 : 0);
    if (enabled != 0) session->room_eq_latched.store(1);
    return 1;
}

extern "C" int yieyu_session_set_restore(yieyu_session *raw,
                                         int declip_enabled,
                                         float declip_strength,
                                         int denoise_enabled,
                                         float denoise_strength) {
    if (!std::isfinite(declip_strength) || !std::isfinite(denoise_strength)) {
        return 0;
    }
    const float safe_declip = clamp_finite(declip_strength, 0.0f, 1.0f, 0.0f);
    const float safe_denoise = clamp_finite(denoise_strength, 0.0f, 1.0f, 0.0f);
    const bool active = (declip_enabled != 0 && safe_declip > 0.0f) ||
                        (denoise_enabled != 0 && safe_denoise > 0.0f);
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    auto restore = load_snapshot(session->restore);
    if (!restore) {
        if (!active) return 1; /* 从未启用就关：不建内核，零成本 */
        yieyu_restore *created =
            yieyu_restore_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0; /* 建不起来如实失败，不假开 */
        try {
            restore = std::make_shared<RestoreHolder>(created);
        } catch (...) {
            yieyu_restore_destroy(created);
            return 0;
        }
        /* 先配置再发布：音频线程看到的内核参数已就位 */
        yieyu_restore_set_params(restore->p, declip_enabled, safe_declip,
                                 denoise_enabled, safe_denoise);
        store_snapshot(session->restore, restore);
        session->restore_latched.store(1);
        return 1;
    }
    /* 已常驻：参数是内核原子量，开关只有干湿平滑无跳变。
     * 两项都关不摘 latch——延迟线保状态，flush 重建才回到零延迟。 */
    yieyu_restore_set_params(restore->p, declip_enabled, safe_declip,
                             denoise_enabled, safe_denoise);
    if (active) session->restore_latched.store(1);
    return 1;
}

extern "C" int yieyu_session_set_orbit8d(yieyu_session *raw, int enabled,
                                         float speed_hz, float strength) {
    if (!std::isfinite(speed_hz) || !std::isfinite(strength)) return 0;
    const float safe_speed = clamp_finite(speed_hz, 0.02f, 0.5f, 0.08f);
    const float safe_strength =
        enabled != 0 ? clamp_finite(strength, 0.0f, 1.0f, 0.8f) : 0.0f;
    auto session = acquire(raw);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->control_mutex);
    if (session->dead.load() != 0) return 0;

    auto orbit8d = load_snapshot(session->orbit8d);
    if (!orbit8d) {
        if (safe_strength <= 0.0f) return 1; /* 从未启用就关：不建内核 */
        yieyu_orbit8d *created =
            yieyu_orbit8d_create(session->sample_rate, session->channels);
        if (created == nullptr) return 0;
        try {
            orbit8d = std::make_shared<Orbit8dHolder>(created);
        } catch (...) {
            yieyu_orbit8d_destroy(created);
            return 0;
        }
        yieyu_orbit8d_set_speed(orbit8d->p, safe_speed);
        yieyu_orbit8d_set_strength(orbit8d->p, safe_strength);
        store_snapshot(session->orbit8d, orbit8d);
        session->orbit8d_latched.store(1);
        return 1;
    }
    yieyu_orbit8d_set_speed(orbit8d->p, safe_speed);
    yieyu_orbit8d_set_strength(orbit8d->p, safe_strength);
    if (safe_strength > 0.0f) session->orbit8d_latched.store(1);
    return 1;
}

extern "C" int yieyu_session_analyze_stereo(yieyu_session *raw,
                                            float *stats_out, int stats_count,
                                            float *gonio_out,
                                            int max_points) {
    if (stats_out == nullptr || stats_count < 9 || gonio_out == nullptr ||
        max_points <= 0) {
        return 0;
    }
    for (int i = 0; i < stats_count; ++i) stats_out[i] = 0.0f;
    auto session = acquire(raw);
    if (!session || session->dead.load() != 0) return 0;

    std::lock_guard<std::mutex> lock(session->analyze_mutex);
    const unsigned long long written =
        session->written.load(std::memory_order_acquire);
    if (written == session->analyzed_stereo) return 0;
    const int need = session->fft_size;
    if (written < (unsigned long long) need) {
        session->analyzed_stereo = written;
        return 0;
    }
    const int capacity = session->ring_capacity;
    const unsigned long long start = written - (unsigned long long) need;
    for (int i = 0; i < need; ++i) {
        const size_t slot =
            (size_t) ((start + (unsigned long long) i) %
                      (unsigned long long) capacity);
        session->stereo_block[(size_t) i * 2] =
            session->ring_stereo[slot * 2].load(std::memory_order_relaxed);
        session->stereo_block[(size_t) i * 2 + 1] =
            session->ring_stereo[slot * 2 + 1].load(
                std::memory_order_relaxed);
    }
    const unsigned long long written_after =
        session->written.load(std::memory_order_acquire);
    if (written_after - start > (unsigned long long) capacity) {
        session->analyzed_stereo = written_after;
        return 0; /* 被生产者套圈，这一帧不可信，丢弃 */
    }
    session->analyzed_stereo = written;
    const auto stats = yieyu::analyzer::analyzeStereo(
        session->stereo_block.data(), need, 2);
    stats_out[0] = stats.peak_l_db;
    stats_out[1] = stats.peak_r_db;
    stats_out[2] = stats.rms_l_db;
    stats_out[3] = stats.rms_r_db;
    stats_out[4] = stats.correlation;
    stats_out[5] = stats.balance;
    stats_out[6] = stats.mid_side_db;
    stats_out[7] = stats.crest_db;
    stats_out[8] = stats.valid ? 1.0f : 0.0f;
    return yieyu::analyzer::goniometerPoints(
        session->stereo_block.data(), need, 2, gonio_out, max_points);
}
