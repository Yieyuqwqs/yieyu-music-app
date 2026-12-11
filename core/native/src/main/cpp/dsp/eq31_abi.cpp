#include "eq31_abi.h"

#include "eq31_presets.h"

#include <atomic>
#include <cmath>
#include <cstring>
#include <new>
#include <vector>

#include "eq31.h"

/*
 * 审查条目 9/37/29/28：
 * - 旧实现 calloc 整个结构体，Eq31Core 里含 std::atomic 成员却从未构造，
 *   bands_/enabled_ 等默认值被清零（bands=0），独立 NativeEq31 只
 *   setEnabled+setGains 不 setBands 时 EQ 是"假开"。现用 new(nothrow)
 *   真正构造，configure 后再显式重置全部原子参数。
 * - 关闭（enabled=0 或 bands=0）时逐字节 memcpy 透传，不再走
 *   /32768 -> *32767 的有损往返（幅值减 1、-32768 变 -32767）。
 * - 非整帧尾部样本 memcpy 直通，不留陈旧数据。
 * - create 全程 try/catch，bad_alloc 转 nullptr，不穿透 extern "C"。
 */
struct yieyu_eq31 {
    yieyu::Eq31Core core;
    int rate = 0;
    int channels = 0;
    int frames_capacity = 4096;
    std::vector<float> pool; /* channels × frames_capacity 平面缓冲，一次分配 */
    float *planar[yieyu::kMaxChannels] = {};
    /* abi 层镜像开关状态（原子）：process 据此决定是否透传，
     * 不依赖内核内部状态是否已淡出完成。 */
    std::atomic<int> enabled{0};
    std::atomic<int> bands{yieyu::kMaxBands};
    std::atomic<int> reset_pending{0};
};

static void eq31_bind_planar(yieyu_eq31 *eq) {
    for (int channel = 0; channel < eq->channels; ++channel) {
        eq->planar[channel] =
            eq->pool.data() + (size_t) channel * (size_t) eq->frames_capacity;
    }
}

extern "C" int yieyu_eq31_preset_count(void) { return yieyu::EQ31_PRESET_COUNT; }

extern "C" int yieyu_eq31_preset_gains(int preset, float *out_db, int capacity) {
    if (out_db == nullptr || capacity < yieyu::EQ31_PRESET_BANDS) return 0;
    const float *table = yieyu::eq31_preset_gains(preset);
    if (table == nullptr) return 0;
    for (int i = 0; i < yieyu::EQ31_PRESET_BANDS; ++i) out_db[i] = table[i];
    return yieyu::EQ31_PRESET_BANDS;
}

extern "C" yieyu_eq31 *yieyu_eq31_create(int sample_rate, int channels) {
    if (sample_rate < 8000 || sample_rate > 768000) return nullptr;
    if (channels < 1 || channels > yieyu::kMaxChannels) return nullptr;

    yieyu_eq31 *eq = new (std::nothrow) yieyu_eq31();
    if (eq == nullptr) return nullptr;
    try {
        eq->rate = sample_rate;
        eq->channels = channels;
        // 一块留 4096 帧（44.1k 下约 93ms）：比 ExoPlayer 常见的块都大
        eq->pool.assign((size_t) channels * (size_t) eq->frames_capacity, 0.0f);
        eq31_bind_planar(eq);
        if (!eq->core.configure(sample_rate, channels)) {
            delete eq;
            return nullptr;
        }
        /* 显式重置原子参数到已知默认值，不依赖构造/清零的偶然结果：
         * 默认 31 段、关闭、headroom 开、增益全 0。 */
        float zero10[yieyu::kTenBands] = {0.0f};
        float zero31[yieyu::kMaxBands] = {0.0f};
        eq->core.setGains10(zero10);
        eq->core.setGains31(zero31);
        eq->core.setBands(yieyu::kMaxBands);
        eq->core.setEnabled(false);
        eq->core.setHeadroom(true);
        eq->enabled.store(0);
        eq->bands.store(yieyu::kMaxBands);
    } catch (...) {
        delete eq;
        return nullptr;
    }
    return eq;
}

extern "C" void yieyu_eq31_destroy(yieyu_eq31 *eq) { delete eq; }

extern "C" void yieyu_eq31_set_gains31(yieyu_eq31 *eq, const float *gains_db, int count) {
    if (eq == nullptr || gains_db == nullptr || count <= 0) return;
    /*
     * 10 段增益下发路径（条目 9）：复用现有签名按长度分发——
     * count==10 视为十段增益并切到 10 段链路；其余按 31 段处理
     * （不足补 0、超出截断）。Kotlin 无需新增 external fun，
     * 传 FloatArray(10) 即可走十段（见报告契约说明）。
     */
    if (count == yieyu::kTenBands) {
        yieyu_eq31_set_gains10(eq, gains_db, count);
        yieyu_eq31_set_bands(eq, yieyu::kTenBands);
        return;
    }
    float table[yieyu::kMaxBands];
    if (count > yieyu::kMaxBands) count = yieyu::kMaxBands;
    for (int index = 0; index < yieyu::kMaxBands; ++index) {
        const float v = index < count ? gains_db[index] : 0.0f;
        table[index] = std::isfinite(v) ? v : 0.0f;
    }
    eq->core.setGains31(table);
}

extern "C" void yieyu_eq31_set_gains10(yieyu_eq31 *eq, const float *gains_db, int count) {
    if (eq == nullptr || gains_db == nullptr || count <= 0) return;
    float table[yieyu::kTenBands];
    if (count > yieyu::kTenBands) count = yieyu::kTenBands;
    for (int index = 0; index < yieyu::kTenBands; ++index) {
        const float v = index < count ? gains_db[index] : 0.0f;
        table[index] = std::isfinite(v) ? v : 0.0f;
    }
    eq->core.setGains10(table);
}

extern "C" void yieyu_eq31_set_bands(yieyu_eq31 *eq, int bands) {
    if (eq == nullptr) return;
    /* 只认 0/10/31，其余归一到 31，避免内核链路选择与 abi 镜像不一致 */
    const int normalized = (bands == 0 || bands == yieyu::kTenBands)
                               ? bands
                               : yieyu::kMaxBands;
    eq->bands.store(normalized);
    eq->core.setBands(normalized);
}

extern "C" void yieyu_eq31_set_enabled(yieyu_eq31 *eq, int enabled) {
    if (eq == nullptr) return;
    eq->enabled.store(enabled != 0 ? 1 : 0);
    eq->core.setEnabled(enabled != 0);
}

extern "C" void yieyu_eq31_set_headroom(yieyu_eq31 *eq, int enabled) {
    if (eq == nullptr) return;
    eq->core.setHeadroom(enabled != 0);
}

extern "C" void yieyu_eq31_reset(yieyu_eq31 *eq) {
    if (eq == nullptr) return;
    /* 延迟到 process 线程块首执行，避免与处理并发清状态 */
    eq->reset_pending.store(1);
}

extern "C" int yieyu_eq31_process_i16(yieyu_eq31 *eq, const int16_t *in, int16_t *out,
                                      int sample_count) {
    if (eq == nullptr || in == nullptr || out == nullptr || sample_count <= 0) return 0;

    const int channels = eq->channels;
    const int total_frames = sample_count / channels;
    const int tail_samples = sample_count - total_frames * channels;

    /* 关闭 = 逐字节透传（含尾部样本），返回帧数 */
    if (eq->enabled.load() == 0 || eq->bands.load() == 0) {
        if (out != in) {
            std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
        }
        return total_frames;
    }

    if (eq->reset_pending.exchange(0) != 0) eq->core.reset();
    int done = 0;
    try {
        while (done < total_frames) {
            int frames = total_frames - done;
            if (frames > eq->frames_capacity) frames = eq->frames_capacity;

            const int16_t *src = in + (size_t) done * (size_t) channels;
            for (int channel = 0; channel < channels; ++channel) {
                float *dst = eq->planar[channel];
                for (int frame = 0; frame < frames; ++frame) {
                    dst[frame] =
                        (float) src[(size_t) frame * (size_t) channels + channel] *
                        (1.0f / 32768.0f);
                }
            }

            eq->core.process(eq->planar, frames, channels);

            int16_t *dst_out = out + (size_t) done * (size_t) channels;
            for (int frame = 0; frame < frames; ++frame) {
                for (int channel = 0; channel < channels; ++channel) {
                    float value = eq->planar[channel][frame];
                    if (!(value > -1.0f && value < 1.0f)) {
                        value = value > 0.0f ? 1.0f : (value < 0.0f ? -1.0f : 0.0f);
                    }
                    dst_out[(size_t) frame * (size_t) channels + channel] =
                        (int16_t) lrintf(value * 32767.0f);
                }
            }
            done += frames;
        }
    } catch (...) {
        /* 内核不应分配；真抛了就整块直通，绝不穿透 JNI/extern "C" */
        if (out != in) {
            std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
        }
        return total_frames;
    }

    /* 非整帧尾巴：直通拷贝，不留 out 里的陈旧数据 */
    if (tail_samples > 0 && out != in) {
        const size_t offset = (size_t) total_frames * (size_t) channels;
        std::memcpy(out + offset, in + offset,
                    (size_t) tail_samples * sizeof(int16_t));
    }
    return done;
}
