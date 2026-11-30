#include "eq31_abi.h"

#include "eq31_presets.h"

#include <cmath>
#include <cstdlib>
#include <cstring>

#include "eq31.h"

struct yieyu_eq31 {
    yieyu::Eq31Core core;
    int rate;
    int channels;
    int frames_capacity;
    float *pool;      /* channels × frames_capacity 的平面缓冲，一次分配 */
    float *planar[yieyu::kMaxChannels];
};

static void eq31_bind_planar(yieyu_eq31 *eq) {
    for (int channel = 0; channel < eq->channels; ++channel) {
        eq->planar[channel] = eq->pool + (size_t) channel * (size_t) eq->frames_capacity;
    }
}

extern "C" int yieyu_eq31_preset_count(void) { return yieyu::EQ31_PRESET_COUNT; }

int yieyu_eq31_preset_gains(int preset, float *out_db, int capacity) {
    if (out_db == nullptr || capacity < yieyu::EQ31_PRESET_BANDS) return 0;
    const float *table = yieyu::eq31_preset_gains(preset);
    if (table == nullptr) return 0;
    for (int i = 0; i < yieyu::EQ31_PRESET_BANDS; ++i) out_db[i] = table[i];
    return yieyu::EQ31_PRESET_BANDS;
}

yieyu_eq31 *yieyu_eq31_create(int sample_rate, int channels) {
    if (sample_rate < 8000 || sample_rate > 768000) return NULL;
    if (channels < 1 || channels > yieyu::kMaxChannels) return NULL;

    yieyu_eq31 *eq = (yieyu_eq31 *) calloc(1, sizeof(yieyu_eq31));
    if (eq == NULL) return NULL;

    eq->rate = sample_rate;
    eq->channels = channels;
    // 一块留 4096 帧（44.1k 下约 93ms）：比 ExoPlayer 常见的块都大，正常一块就处理完
    eq->frames_capacity = 4096;
    eq->pool = (float *) calloc((size_t) channels * (size_t) eq->frames_capacity, sizeof(float));
    if (eq->pool == NULL) {
        free(eq);
        return NULL;
    }
    eq31_bind_planar(eq);

    if (!eq->core.configure(sample_rate, channels)) {
        free(eq->pool);
        free(eq);
        return NULL;
    }
    return eq;
}

extern "C" void yieyu_eq31_destroy(yieyu_eq31 *eq) {
    if (eq == NULL) return;
    free(eq->pool);
    free(eq);
}

extern "C" void yieyu_eq31_set_gains31(yieyu_eq31 *eq, const float *gains_db, int count) {
    float table[yieyu::kMaxBands];
    if (eq == NULL || gains_db == NULL) return;
    if (count > yieyu::kMaxBands) count = yieyu::kMaxBands;
    for (int index = 0; index < yieyu::kMaxBands; ++index) {
        table[index] = index < count ? gains_db[index] : 0.0f;
    }
    eq->core.setGains31(table);
}

extern "C" void yieyu_eq31_set_gains10(yieyu_eq31 *eq, const float *gains_db, int count) {
    float table[yieyu::kTenBands];
    if (eq == NULL || gains_db == NULL) return;
    if (count > yieyu::kTenBands) count = yieyu::kTenBands;
    for (int index = 0; index < yieyu::kTenBands; ++index) {
        table[index] = index < count ? gains_db[index] : 0.0f;
    }
    eq->core.setGains10(table);
}

extern "C" void yieyu_eq31_set_bands(yieyu_eq31 *eq, int bands) {
    if (eq == NULL) return;
    eq->core.setBands(bands);
}

extern "C" void yieyu_eq31_set_enabled(yieyu_eq31 *eq, int enabled) {
    if (eq == NULL) return;
    eq->core.setEnabled(enabled != 0);
}

extern "C" void yieyu_eq31_set_headroom(yieyu_eq31 *eq, int enabled) {
    if (eq == NULL) return;
    eq->core.setHeadroom(enabled != 0);
}

extern "C" void yieyu_eq31_reset(yieyu_eq31 *eq) {
    if (eq == NULL) return;
    eq->core.reset();
}

extern "C" int yieyu_eq31_process_i16(yieyu_eq31 *eq, const int16_t *in, int16_t *out, int sample_count) {
    if (eq == NULL || in == NULL || out == NULL || sample_count <= 0) return 0;

    const int channels = eq->channels;
    const int total_frames = sample_count / channels;
    int done = 0;

    while (done < total_frames) {
        int frames = total_frames - done;
        if (frames > eq->frames_capacity) frames = eq->frames_capacity;

        const int16_t *src = in + (size_t) done * (size_t) channels;
        /* 交错 → 平面 float；只在 C++ 里搬一次，Kotlin 侧不参与 */
        for (int channel = 0; channel < channels; ++channel) {
            float *dst = eq->planar[channel];
            for (int frame = 0; frame < frames; ++frame) {
                dst[frame] = (float) src[(size_t) frame * (size_t) channels + channel] * (1.0f / 32768.0f);
            }
        }

        eq->core.process(eq->planar, frames, channels);

        int16_t *dstOut = out + (size_t) done * (size_t) channels;
        for (int frame = 0; frame < frames; ++frame) {
            for (int channel = 0; channel < channels; ++channel) {
                float value = eq->planar[channel][frame];
                /* 脏数据兜底：NaN / ±Inf / 越界一律夹回合法范围，绝不外流 */
                if (!(value > -1.0f && value < 1.0f)) {
                    value = value > 0.0f ? 1.0f : (value < 0.0f ? -1.0f : 0.0f);
                }
                dstOut[(size_t) frame * (size_t) channels + channel] =
                        (int16_t) lrintf(value * 32767.0f);
            }
        }
        done += frames;
    }
    return done;
}
