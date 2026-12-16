#include "conv_abi.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <utility>
#include <vector>

#include "convolver.h"
#include "wav_reader.h"

/** 卷积混响 abi 层同步（审查条目 5/21/26/27/29/33）：
 * 旧实现两个内核 cores[2] + 非原子 active/fade/wet 参数。 */
namespace {

constexpr int kMaxIrSeconds = 4;
constexpr int kScratchSamples = 8192;
constexpr int kMaxWavBytes = 64 * 1024 * 1024;

struct CoreHolder {
    yieyu::ConvolverCore core;
};

float clamp_float(float v, float lo, float hi, float fallback) {
    if (!std::isfinite(v)) return fallback;
    return v < lo ? lo : (v > hi ? hi : v);
}

uint32_t read_u32le(const uint8_t *p) {
    return (uint32_t) p[0] | ((uint32_t) p[1] << 8) | ((uint32_t) p[2] << 16) |
           ((uint32_t) p[3] << 24);
}
uint16_t read_u16le(const uint8_t *p) {
    return (uint16_t) ((uint16_t) p[0] | ((uint16_t) p[1] << 8));
}

/** 装载前预检（条目 21）：只扫 RIFF chunk 头，不分配样本缓冲，先查格式/声道/采样率/时长，超限直接拒绝，
 * 避免大文件先吃内存再在内核里因时长被拒。返回 true 表示值得继续 parse_wav。 */
bool wav_precheck(const uint8_t *bytes, int size) {
    if (bytes == nullptr || size < 44 || size > kMaxWavBytes) return false;
    if (std::memcmp(bytes, "RIFF", 4) != 0 ||
        std::memcmp(bytes + 8, "WAVE", 4) != 0) return false;

    int format = 0;
    int channels = 0;
    int sample_rate = 0;
    int bits = 0;
    int64_t data_size = -1;

    int64_t pos = 12;
    while (pos + 8 <= size) {
        const uint8_t *header = bytes + pos;
        const uint32_t chunk_size = read_u32le(header + 4);
        const int64_t body = pos + 8;
        if (body + (int64_t) chunk_size > size && std::memcmp(header, "data", 4) != 0) {
            return false;
        }
        if (std::memcmp(header, "fmt ", 4) == 0) {
            if (chunk_size < 16 || body + 16 > size) return false;
            format = read_u16le(bytes + body);
            channels = read_u16le(bytes + body + 2);
            sample_rate = (int) read_u32le(bytes + body + 4);
            bits = read_u16le(bytes + body + 14);
            if (format == 0xFFFE && chunk_size >= 26 && body + 26 <= size) {
                format = read_u16le(bytes + body + 24);
            }
        } else if (std::memcmp(header, "data", 4) == 0) {
            const int64_t available = (int64_t) size - body;
            data_size = (int64_t) chunk_size < available ? (int64_t) chunk_size
                                                          : available;
        }
        if (chunk_size == 0) break;
        pos = body + (int64_t) chunk_size + (chunk_size & 1u);
    }

    if (data_size <= 0) return false;
    if (channels != 1 && channels != 2 && channels != 4) return false;
    if (sample_rate < 8000 || sample_rate > 192000) return false;
    if (!((format == 1 && (bits == 8 || bits == 16 || bits == 24 || bits == 32)) ||
          (format == 3 && bits == 32))) return false;
    const int64_t frame_bytes = (int64_t) (bits / 8) * channels;
    if (frame_bytes <= 0) return false;
    const int64_t frames = data_size / frame_bytes;
    if (frames <= 0) return false;
    /* 时长先查：IR 超过 4 秒在分配样本前就拒绝 */
    if (frames > (int64_t) sample_rate * kMaxIrSeconds) return false;
    return true;
}

float fade_shape(float t) {
    if (t <= 0.0f) return 0.0f;
    if (t >= 1.0f) return 1.0f;
    return 0.5f - 0.5f * std::cos(3.14159265358979f * t);
}

int16_t clamp_i16(float v) {
    if (!(v == v)) return 0;
    if (v > 32767.0f) return 32767;
    if (v < -32768.0f) return -32768;
    return (int16_t) v;
}

}  // namespace

struct yieyu_conv {
    int sample_rate = 44100;
    int channels = 2;
    int ramp_total = 1;
    int fade_total = 2;

    /* 原子发布的内核快照（shared_ptr 原子操作，C++17 自由函数形式） */
    std::shared_ptr<CoreHolder> active_core;
    std::shared_ptr<CoreHolder> pending_core;
    /* 音频线程独占：交叉淡化中的旧核队列。淡化中再切换时旧核不丢弃：
     * 每份按切换瞬间它的实际权重继续淡出，新核权重 = 1 - 各旧核剩余权重和，
     * 任意时刻总权重恒为 1，快速来回切房间不再咔哒。 */
    struct FadingCore {
        std::shared_ptr<CoreHolder> core;
        float weight = 0.0f; /* 切换瞬间的贡献权重 */
        int fade_pos = 0;
    };
    std::vector<FadingCore> fading_cores;

    /* 控制线程写、音频线程读的参数（全部原子） */
    std::atomic<float> wet{1.0f};
    std::atomic<float> dry_gain{1.0f};
    std::atomic<float> wet_gain{2.4f};
    std::atomic<int> enabled_target{0};
    std::atomic<int> pending_disable{0};
    std::atomic<unsigned> ramp_generation{0};
    std::atomic<unsigned> reset_generation{0};
    std::atomic<int> ever_loaded{0};

    /* 音频线程独占的 ramp 状态（干声与湿声一起 ramp：
     * 房间 dry 常为 0.6 甚至 0，只淡湿声会在开关瞬间干声阶跃爆点） */
    float wet_now = 0.0f;
    float dry_now = 1.0f;
    float ramp_from = 0.0f;
    float ramp_from_dry = 1.0f;
    int ramp_left = 0;
    unsigned seen_ramp_generation = 0;
    unsigned seen_reset_generation = 0;

    /* 预分配 scratch（create 时定死，process 不分配） */
    std::vector<int16_t> dry_scratch;
    std::vector<int16_t> wet_scratch;
    std::vector<float> mix_scratch;
    std::vector<float> weight_scratch;

    std::mutex load_mutex; /* 串行化并发 load，音频线程不取 */
};

extern "C" yieyu_conv *yieyu_conv_create(int sample_rate, int channels) {
    if (sample_rate < 8000 || sample_rate > 192000) return nullptr;
    if (channels < 1 || channels > 2) return nullptr;
    auto *c = new (std::nothrow) yieyu_conv();
    if (c == nullptr) return nullptr;
    try {
        c->sample_rate = sample_rate;
        c->channels = channels;
        c->ramp_total = sample_rate * 30 / 1000 * channels; /* 按样本计，30ms */
        if (c->ramp_total < 1) c->ramp_total = 1;
        c->fade_total = sample_rate * 150 / 1000;
        if (c->fade_total < 2) c->fade_total = 2;
        c->dry_scratch.assign(kScratchSamples, 0);
        c->wet_scratch.assign(kScratchSamples, 0);
        c->mix_scratch.assign(kScratchSamples, 0.0f);
        c->weight_scratch.assign(kScratchSamples, 0.0f);
        auto holder = std::make_shared<CoreHolder>();
        if (!holder->core.configure(sample_rate, channels)) {
            delete c;
            return nullptr;
        }
        holder->core.set_enabled(0);
        std::atomic_store_explicit(&c->active_core, holder,
                                   std::memory_order_release);
    } catch (...) {
        delete c;
        return nullptr;
    }
    return c;
}

extern "C" void yieyu_conv_destroy(yieyu_conv *c) { delete c; }

extern "C" int yieyu_conv_load_wav(yieyu_conv *c, const uint8_t *bytes, int size) {
    if (c == nullptr || bytes == nullptr || size <= 0) return 0;
    if (!wav_precheck(bytes, size)) return 0;

    std::lock_guard<std::mutex> lock(c->load_mutex);
    try {
        yieyu::WavData wav;
        if (!yieyu::parse_wav(bytes, size, &wav)) return 0;
        if (wav.frames > wav.sample_rate * kMaxIrSeconds) return 0;

        /* 新房间在发布前完整建好；任何一步失败旧 IR 都不受影响 */
        auto holder = std::make_shared<CoreHolder>();
        if (!holder->core.configure(c->sample_rate, c->channels)) return 0;
        if (!holder->core.load_ir(wav.samples.data(), wav.frames, wav.channels,
                                  wav.sample_rate)) {
            return 0;
        }
        /* 启用状态跟随当前目标：preset=0 时装载不擅自 enable（条目 33） */
        holder->core.set_enabled(c->enabled_target.load() != 0 ? 1 : 0);
        c->ever_loaded.store(1);
        /* 原子发布；音频线程块首取走并交叉淡化。未被取走的旧 pending
         * 被替换后靠引用计数回收，不会 UAF。 */
        std::atomic_store_explicit(&c->pending_core, holder,
                                   std::memory_order_release);
        return 1;
    } catch (...) {
        return 0;
    }
}

extern "C" int yieyu_conv_ready(yieyu_conv *c) {
    if (c == nullptr) return 0;
    auto pending = std::atomic_load_explicit(&c->pending_core,
                                             std::memory_order_acquire);
    if (pending && pending->core.ready()) return 1;
    auto active = std::atomic_load_explicit(&c->active_core,
                                            std::memory_order_acquire);
    return (active && active->core.ready()) ? 1 : 0;
}

extern "C" int yieyu_conv_enabled(yieyu_conv *c) {
    if (c == nullptr) return 0;
    if (c->pending_disable.load() != 0) return 1; /* 还在淡出，算没关完 */
    if (c->enabled_target.load() == 0) return 0;
    auto active = std::atomic_load_explicit(&c->active_core,
                                            std::memory_order_acquire);
    return (active && active->core.enabled()) ? 1 : 0;
}

extern "C" void yieyu_conv_set_wet(yieyu_conv *c, float wet) {
    if (c == nullptr) return;
    const float clamped = clamp_float(wet, 0.0f, 1.0f, 0.0f);
    c->wet.store(clamped);
    if (clamped > 0.0f) c->pending_disable.store(0);
    c->wet_gain.store(clamped * 2.4f);
    c->dry_gain.store(1.0f - 0.35f * clamped);
    c->ramp_generation.fetch_add(1);
}

extern "C" void yieyu_conv_set_mix(yieyu_conv *c, float dry, float wet_gain) {
    if (c == nullptr) return;
    c->dry_gain.store(clamp_float(dry, 0.0f, 2.0f, 1.0f));
    c->wet_gain.store(clamp_float(wet_gain, 0.0f, 3.0f, 0.0f));
    if (c->wet_gain.load() > 0.0f) c->pending_disable.store(0);
    c->ramp_generation.fetch_add(1);
}

extern "C" void yieyu_conv_set_enabled(yieyu_conv *c, int on) {
    if (c == nullptr) return;
    if (on != 0) {
        const bool was_on = c->enabled_target.load() != 0 &&
                            c->pending_disable.load() == 0;
        c->enabled_target.store(1);
        c->pending_disable.store(0);
        auto active = std::atomic_load_explicit(&c->active_core,
                                                std::memory_order_acquire);
        if (active) active->core.set_enabled(1);
        auto pending = std::atomic_load_explicit(&c->pending_core,
                                                 std::memory_order_acquire);
        if (pending) pending->core.set_enabled(1);
        if (!was_on) {
            /* 从关到开：通知音频线程把湿声从 0 淡入（generation 触发 ramp，
             * wet_now 由音频线程自己归零，控制线程不直接写它） */
            c->ramp_generation.fetch_add(1);
        }
        return;
    }
    /* 关：先淡出湿声，淡完音频线程真正 disable 内核 */
    c->enabled_target.store(0);
    auto active = std::atomic_load_explicit(&c->active_core,
                                            std::memory_order_acquire);
    if (active && active->core.enabled()) {
        c->pending_disable.store(1);
        c->ramp_generation.fetch_add(1);
    } else {
        c->pending_disable.store(0);
    }
}

extern "C" void yieyu_conv_reset(yieyu_conv *c) {
    if (c == nullptr) return;
    /* 延迟到音频线程块首执行，避免与 process 并发 reset 内核状态 */
    c->reset_generation.fetch_add(1);
    c->pending_disable.store(0);
}

extern "C" void yieyu_conv_debug(yieyu_conv *c, int *out, int count) {
    if (c == nullptr || out == nullptr || count <= 0) return;
    /* 与 yieyu_conv_ready 一致：刚 load 的新房间还在 pending（等音频线程块首取走交叉淡化），
     * debug 应报这份已装载 IR 的分区/探针。 */
    auto holder = std::atomic_load_explicit(&c->pending_core,
                                            std::memory_order_acquire);
    if (!holder) {
        holder = std::atomic_load_explicit(&c->active_core,
                                           std::memory_order_acquire);
    }
    if (!holder) {
        for (int i = 0; i < count && i < 10; ++i) out[i] = 0;
        return;
    }
    auto &core = holder->core;
    const unsigned long long blocks = core.blocks_done();
    const int values[10] = {
        yieyu_conv_ready(c),
        yieyu_conv_enabled(c),
        core.partitions(),
        (int) (blocks > 2147483647ULL ? 2147483647ULL : blocks),
        core.last_peak(),
        core.probe_h(),
        core.probe_x(),
        core.probe_acc(),
        core.probe_in_first(),
        core.probe_frames(),
    };
    for (int i = 0; i < count && i < 10; ++i) out[i] = values[i];
}

extern "C" int yieyu_conv_process_i16(yieyu_conv *c, const int16_t *in, int16_t *out,
                                      int sample_count) {
    if (c == nullptr || in == nullptr || out == nullptr || sample_count <= 0) return 0;
    const int channels = c->channels;
    const int frames = sample_count / channels;
    const int frame_samples = frames * channels;
    const int tail_samples = sample_count - frame_samples;

    try {
        /* 块首：取走新发布的内核快照，开始交叉淡化（旧核引用计数延迟回收） */
        auto pending = std::atomic_exchange_explicit(
            &c->pending_core, std::shared_ptr<CoreHolder>(),
            std::memory_order_acq_rel);
        if (pending) {
            auto old = std::atomic_load_explicit(&c->active_core,
                                                 std::memory_order_acquire);
            std::atomic_store_explicit(&c->active_core, pending,
                                       std::memory_order_release);
            if (old && old->core.ready() && old->core.enabled() &&
                pending->core.enabled()) {
                /* 现有淡出核按当前剩余权重续淡，旧 active 按它当前权重入队 */
                float fading_sum = 0.0f;
                for (auto &entry : c->fading_cores) {
                    entry.weight *= 1.0f - fade_shape(
                        (float) (entry.fade_pos / channels) /
                        (float) c->fade_total);
                    entry.fade_pos = 0;
                    fading_sum += entry.weight;
                }
                c->fading_cores.push_back(
                    {old, 1.0f - fading_sum, 0});
                /* 队列封顶：丢权重最小的（最不 audible），防连点堆爆 CPU */
                while (c->fading_cores.size() > 4) {
                    size_t smallest = 0;
                    for (size_t i = 1; i < c->fading_cores.size(); ++i) {
                        if (c->fading_cores[i].weight <
                            c->fading_cores[smallest].weight) {
                            smallest = i;
                        }
                    }
                    c->fading_cores.erase(
                        c->fading_cores.begin() + (long) smallest);
                }
            } else {
                c->fading_cores.clear();
                /* 首次装载/此前未出声：湿声从 0 淡入、干声从 1 滑到
                 * 房间值，避免冷启动爆点与音量阶跃 */
                c->wet_now = 0.0f;
                c->dry_now = 1.0f;
                c->ramp_from = 0.0f;
                c->ramp_from_dry = 1.0f;
                c->ramp_left = c->ramp_total;
            }
            /* load 清掉残留淡出状态（条目 33：淡出中 load 关不掉）：
             * 新核已按 enabled_target 设置开关，旧的淡出目标作废 */
            c->pending_disable.store(0);
        }

        const unsigned reset_gen = c->reset_generation.load();
        if (reset_gen != c->seen_reset_generation) {
            c->seen_reset_generation = reset_gen;
            auto active = std::atomic_load_explicit(&c->active_core,
                                                    std::memory_order_acquire);
            if (active) active->core.reset();
            for (auto &entry : c->fading_cores) entry.core->core.reset();
            c->fading_cores.clear();
            c->wet_now = 0.0f;
            c->dry_now = 1.0f;
            c->ramp_left = 0;
        }

        const unsigned ramp_gen = c->ramp_generation.load();
        if (ramp_gen != c->seen_ramp_generation) {
            c->seen_ramp_generation = ramp_gen;
            c->ramp_from = c->wet_now;
            c->ramp_from_dry = c->dry_now;
            c->ramp_left = c->ramp_total;
        }

        auto active = std::atomic_load_explicit(&c->active_core,
                                                std::memory_order_acquire);
        if (!active || !active->core.ready() ||
            (!active->core.enabled() && c->pending_disable.load() == 0)) {
            if (out != in) {
                std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
            }
            c->fading_cores.clear();
            return frames;
        }

        const bool disabling = c->pending_disable.load() != 0;
        const float wet_target = disabling ? 0.0f : c->wet_gain.load();
        /* 淡出时干声滑回 1：淡完切直通不再阶跃（电话房 dry=0 最明显） */
        const float dry_target = disabling ? 1.0f : c->dry_gain.load();
        const int chunk_samples =
            kScratchSamples - (kScratchSamples % channels);

        int done_samples = 0;
        while (done_samples < frame_samples) {
            int chunk = frame_samples - done_samples;
            if (chunk > chunk_samples) chunk = chunk_samples;
            const int16_t *src = in + done_samples;
            int16_t *dst = out + done_samples;

            /* 干声副本（原地处理时 in 已被湿声覆盖） */
            std::memcpy(c->dry_scratch.data(), src,
                        (size_t) chunk * sizeof(int16_t));
            active->core.process_i16(src, dst, chunk);

            /* 各淡出核逐个跑进 wet_scratch 再按权重累加到 mix_scratch */
            /* 权重逐帧算：整块一个权重会在块边界阶跃出噪点 */
            const bool crossfading = !c->fading_cores.empty();
            if (crossfading) {
                std::fill(c->mix_scratch.begin(),
                          c->mix_scratch.begin() + chunk, 0.0f);
                std::fill(c->weight_scratch.begin(),
                          c->weight_scratch.begin() + chunk, 0.0f);
                for (auto &entry : c->fading_cores) {
                    entry.core->core.process_i16(
                        c->dry_scratch.data(), c->wet_scratch.data(), chunk);
                    for (int i = 0; i < chunk; ++i) {
                        const float w = entry.weight * (1.0f - fade_shape(
                            (float) ((entry.fade_pos + i) / channels) /
                            (float) c->fade_total));
                        c->mix_scratch[i] += (float) c->wet_scratch[i] * w;
                        c->weight_scratch[i] += w;
                    }
                }
            }

            for (int i = 0; i < chunk; ++i) {
                float wet = wet_target;
                float dry = dry_target;
                if (c->ramp_left > 0) {
                    --c->ramp_left;
                    const float t =
                        1.0f - (float) c->ramp_left / (float) c->ramp_total;
                    wet = c->ramp_from + (wet_target - c->ramp_from) * t;
                    dry = c->ramp_from_dry +
                          (dry_target - c->ramp_from_dry) * t;
                }
                c->wet_now = wet;
                c->dry_now = dry;

                float wet_sample = (float) dst[i];
                if (crossfading) {
                    /* 新核权重补足到 1；fade 进度在块尾统一推进 */
                    wet_sample = c->mix_scratch[i] +
                        wet_sample * (1.0f - c->weight_scratch[i]);
                }
                /* 软限幅混音：湿声电平上调后大 wetGain 不硬削波 */
                const float mixed = (float) c->dry_scratch[i] * dry +
                    wet_sample * wet;
                const float ax = std::fabs(mixed) / 32768.0f;
                const float soft = ax <= 0.8f
                    ? mixed
                    : (mixed < 0.0f ? -1.0f : 1.0f) * 32768.0f *
                        (0.8f + 0.2f * std::tanh((ax - 0.8f) / 0.2f));
                dst[i] = clamp_i16(soft);
            }
            done_samples += chunk;

            for (auto &entry : c->fading_cores) entry.fade_pos += chunk;
            c->fading_cores.erase(
                std::remove_if(c->fading_cores.begin(), c->fading_cores.end(),
                               [&](const yieyu_conv::FadingCore &entry) {
                                   return entry.fade_pos / channels >=
                                          c->fade_total;
                               }),
                c->fading_cores.end());
        }

        if (c->pending_disable.load() != 0 && c->ramp_left == 0 &&
            c->wet_now <= 0.001f) {
            active->core.set_enabled(0);
            for (auto &entry : c->fading_cores) {
                entry.core->core.set_enabled(0);
            }
            c->pending_disable.store(0);
        }
    } catch (...) {
        if (out != in) {
            std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
        }
        return frames;
    }

    if (tail_samples > 0 && out != in) {
        std::memcpy(out + frame_samples, in + frame_samples,
                    (size_t) tail_samples * sizeof(int16_t));
    }
    return frames;
}
