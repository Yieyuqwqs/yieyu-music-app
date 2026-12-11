/**
 * 模拟黑胶 / 胆机的 C ABI 实现。
 *
 * 内核（dsp/vinyl.h）是平面 float 的 C++17 类；这一层负责：
 *  1. 交错 PCM16 → 平面 float（/32768）
 *  2. 调内核的参数
 *  3. 平面 float → 交错 PCM16（+32767 限幅）
 *
 * 音频线程上零分配：所有缓冲在 create 时按最大声道数一次性备好，
 * 超过单块容量的输入分块处理（旧实现 >8192 帧 memcpy 后返回 0，
 * 调用方会误判"不可用"并回退，审查条目 37）。
 * 关闭时逐字节 memcpy 透传并返回帧数，不走有损的 float 往返。
 */
#include "vinyl_abi.h"

#include "vinyl.h"

#include <algorithm>
#include <atomic>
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

    std::vector<float> planar_in;
    std::vector<float> planar_out;
    float *in_ptrs[kMaxChannels] = {};
    float *out_ptrs[kMaxChannels] = {};
    int capacity = 0;
    /* abi 镜像开关（原子）：关闭时 process 直接透传 */
    std::atomic<int> enabled{0};
    std::atomic<int> reset_pending{0};
};

extern "C" yieyu_vinyl *yieyu_vinyl_create(int sample_rate, int channels) {
    if (sample_rate < 8000 || sample_rate > 768000) return nullptr;
    if (channels < 1 || channels > kMaxChannels) return nullptr;

    auto *v = new (std::nothrow) yieyu_vinyl();
    if (v == nullptr) return nullptr;
    try {
        if (!v->core.configure(sample_rate, channels)) {
            delete v;
            return nullptr;
        }
        v->channels = channels;
        v->capacity = 8192;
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
    v->enabled.store(0);
    v->core.setEnabled(false);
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
    if (v == nullptr) return;
    v->enabled.store(on != 0 ? 1 : 0);
    v->core.setEnabled(on != 0);
}
extern "C" void yieyu_vinyl_reset(yieyu_vinyl *v) {
    if (v != nullptr) v->reset_pending.store(1);
}

extern "C" int yieyu_vinyl_process_i16(yieyu_vinyl *v, const int16_t *in, int16_t *out,
                                       int sample_count) {
    if (v == nullptr || in == nullptr || out == nullptr || sample_count <= 0) return 0;

    const int frames = sample_count / v->channels;
    const int tail_samples = sample_count - frames * v->channels;

    /* 关闭 = 逐字节透传并返回帧数（旧实现仍走 float 往返，幅值减 1） */
    if (v->enabled.load() == 0) {
        if (out != in) {
            std::memcpy(out, in, static_cast<size_t>(sample_count) * sizeof(int16_t));
        }
        return frames;
    }

    if (v->reset_pending.exchange(0) != 0) v->core.reset();
    int done = 0;
    try {
        while (done < frames) {
            const int chunk = std::min(frames - done, v->capacity);
            const int16_t *src = in + static_cast<size_t>(done) * v->channels;
            int16_t *dst = out + static_cast<size_t>(done) * v->channels;

            for (int ch = 0; ch < v->channels; ++ch) {
                float *plane = v->in_ptrs[ch];
                for (int frame = 0; frame < chunk; ++frame) {
                    plane[frame] =
                        static_cast<float>(src[frame * v->channels + ch]) *
                        (1.0f / 32768.0f);
                }
            }

            v->core.process(v->in_ptrs, chunk, v->channels);

            for (int ch = 0; ch < v->channels; ++ch) {
                const float *plane = v->in_ptrs[ch];
                for (int frame = 0; frame < chunk; ++frame) {
                    const float value = clamp1(plane[frame]);
                    dst[frame * v->channels + ch] =
                        static_cast<int16_t>(std::lround(value * 32767.0f));
                }
            }
            done += chunk;
        }
    } catch (...) {
        if (out != in) {
            std::memcpy(out, in, static_cast<size_t>(sample_count) * sizeof(int16_t));
        }
        return frames;
    }

    if (tail_samples > 0 && out != in) {
        const size_t offset = static_cast<size_t>(frames) * v->channels;
        std::memcpy(out + offset, in + offset,
                    static_cast<size_t>(tail_samples) * sizeof(int16_t));
    }
    return done;
}
