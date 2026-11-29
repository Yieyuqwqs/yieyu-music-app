/**
 * 模拟黑胶 / 胆机的 C ABI 实现。
 *
 * 内核（dsp/vinyl.h）是平面 float 的 C++17 类；这一层负责：
 *  1. 交错 PCM16 → 平面 float（/32768）
 *  2. 调内核的参数
 *  3. 平面 float → 交错 PCM16（+32767 限幅）
 *
 * 音频线程上零分配：所有缓冲在 create 时按最大声道数一次性备好。
 */
#include "vinyl_abi.h"

#include "vinyl.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <new>
#include <vector>

namespace {

constexpr int kMaxChannels = 8;

inline float clamp1(float x) {
    if (!(x == x)) return 0.0f;              // NaN → 0
    if (x > 1.0f) return 1.0f;
    if (x < -1.0f) return -1.0f;
    return x;
}

}  // namespace

struct yieyu_vinyl {
    yieyu::vinyl::VinylCore core;
    int channels = 2;

    // 平面缓冲：data[ch] 指向 planar[ch * capacity]
    std::vector<float> planar_in;
    std::vector<float> planar_out;
    float* in_ptrs[kMaxChannels] = {};
    float* out_ptrs[kMaxChannels] = {};
    int capacity = 0;
};

extern "C" yieyu_vinyl *yieyu_vinyl_create(int sample_rate, int channels) {
    if (channels < 1 || channels > kMaxChannels) return nullptr;

    auto *v = new (std::nothrow) yieyu_vinyl();
    if (v == nullptr) return nullptr;
    if (!v->core.configure(sample_rate, channels)) {
        delete v;
        return nullptr;
    }
    v->channels = channels;

    // 单块上限 8192 帧，够任何 AudioTrack 缓冲
    v->capacity = 8192;
    try {
        v->planar_in.assign(static_cast<size_t>(kMaxChannels) * v->capacity, 0.0f);
        v->planar_out.assign(static_cast<size_t>(kMaxChannels) * v->capacity, 0.0f);
    } catch (...) {
        delete v;
        return nullptr;
    }
    for (int ch = 0; ch < kMaxChannels; ++ch) {
        v->in_ptrs[ch] = v->planar_in.data() + static_cast<long>(ch) * v->capacity;
        v->out_ptrs[ch] = v->planar_out.data() + static_cast<long>(ch) * v->capacity;
    }
    return v;
}

extern "C" void yieyu_vinyl_destroy(yieyu_vinyl *v) { delete v; }

extern "C" void yieyu_vinyl_set_amount(yieyu_vinyl *v, float amount) {
    if (v != nullptr) v->core.setAmount(amount);
}
extern "C" void yieyu_vinyl_set_tube(yieyu_vinyl *v, int on) {
    if (v != nullptr) v->core.setTube(on != 0);
}
extern "C" void yieyu_vinyl_set_noise(yieyu_vinyl *v, int on) {
    if (v != nullptr) v->core.setNoise(on != 0);
}
extern "C" void yieyu_vinyl_set_wow(yieyu_vinyl *v, int on) {
    if (v != nullptr) v->core.setWow(on != 0);
}
extern "C" void yieyu_vinyl_set_quality(yieyu_vinyl *v, int hi) {
    if (v != nullptr) v->core.setQuality(hi != 0);
}
extern "C" void yieyu_vinyl_set_lpf(yieyu_vinyl *v, int on) {
    if (v != nullptr) v->core.setLpf(on != 0);
}
extern "C" void yieyu_vinyl_set_enabled(yieyu_vinyl *v, int on) {
    if (v != nullptr) v->core.setEnabled(on != 0);
}
extern "C" void yieyu_vinyl_reset(yieyu_vinyl *v) {
    if (v != nullptr) v->core.reset();
}

extern "C" int yieyu_vinyl_process_i16(yieyu_vinyl *v, const int16_t *in, int16_t *out,
                                       int sample_count) {
    if (v == nullptr || in == nullptr || out == nullptr || sample_count <= 0) return 0;

    const int frames = sample_count / v->channels;
    if (frames <= 0) return 0;
    if (frames > v->capacity) {
        // 超过预分配上限时不做处理，直接直通 —— 宁可不加料，也不能写越界
        memcpy(out, in, static_cast<size_t>(sample_count) * sizeof(int16_t));
        return 0;
    }

    // 交错 i16 → 平面 float
    for (int ch = 0; ch < v->channels; ++ch) {
        float *plane = v->in_ptrs[ch];
        for (int frame = 0; frame < frames; ++frame) {
            plane[frame] = static_cast<float>(in[frame * v->channels + ch]) * (1.0f / 32768.0f);
        }
    }

    v->core.process(v->in_ptrs, frames, v->channels);

    // 平面 float → 交错 i16（内核就地写进 in_ptrs）
    for (int ch = 0; ch < v->channels; ++ch) {
        const float *plane = v->in_ptrs[ch];
        for (int frame = 0; frame < frames; ++frame) {
            const float value = clamp1(plane[frame]);
            out[frame * v->channels + ch] = static_cast<int16_t>(std::lround(value * 32767.0f));
        }
    }
    return frames;
}
