/**
 * 人声消除 / 伴奏 + 人声增强的 C ABI 实现。
 *
 * 内核（dsp/vocal.h）直接吃交错 PCM16，这一层只负责对象生命周期
 * 与参数转发，不做任何 DSP、不碰 gain 契约。
 */
#include "vocal_abi.h"

#include "vocal.h"

#include <new>

struct yieyu_vocal {
    yieyu::vocal::VocalCore core;
};

extern "C" yieyu_vocal *yieyu_vocal_create(int sample_rate, int channels) {
    auto *v = new (std::nothrow) yieyu_vocal();
    if (v == nullptr) return nullptr;
    if (!v->core.configure(sample_rate, channels)) {
        delete v;
        return nullptr;
    }
    return v;
}

extern "C" void yieyu_vocal_destroy(yieyu_vocal *v) { delete v; }

extern "C" int yieyu_vocal_set_mode(yieyu_vocal *v, int mode) {
    return (v != nullptr && v->core.setMode(mode)) ? 1 : 0;
}

extern "C" int yieyu_vocal_set_strength(yieyu_vocal *v, float strength) {
    return (v != nullptr && v->core.setStrength(strength)) ? 1 : 0;
}

extern "C" int yieyu_vocal_mode(const yieyu_vocal *v) {
    return v != nullptr ? v->core.mode() : 0;
}

extern "C" float yieyu_vocal_strength(const yieyu_vocal *v) {
    return v != nullptr ? v->core.strength() : 0.0f;
}

extern "C" void yieyu_vocal_reset(yieyu_vocal *v) {
    if (v != nullptr) v->core.reset();
}

extern "C" int yieyu_vocal_latency_frames(const yieyu_vocal *v) {
    return v != nullptr ? v->core.latencyFrames() : -1;
}

extern "C" int yieyu_vocal_can_separate(const yieyu_vocal *v) {
    return (v != nullptr && v->core.canSeparate()) ? 1 : 0;
}

extern "C" int yieyu_vocal_channels(const yieyu_vocal *v) {
    return v != nullptr ? v->core.channels() : 0;
}

extern "C" int yieyu_vocal_sample_rate(const yieyu_vocal *v) {
    return v != nullptr ? v->core.sampleRate() : 0;
}

extern "C" int yieyu_vocal_process_i16(yieyu_vocal *v, const int16_t *in, int16_t *out,
                                       int sample_count) {
    if (v == nullptr) return 0;
    return v->core.process_i16(in, out, sample_count);
}
