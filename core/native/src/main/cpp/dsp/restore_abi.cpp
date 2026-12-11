/**
 * 修复内核（去削波 + 降噪）的 C ABI 实现。
 *
 * 内核（dsp/restore.h）直接吃交错 PCM16，这一层只负责对象生命周期
 * 与参数转发，不做任何 DSP。
 */
#include "restore_abi.h"

#include "restore.h"

#include <new>

struct yieyu_restore {
    yieyu::restore::RestoreCore core;
};

extern "C" yieyu_restore *yieyu_restore_create(int sample_rate, int channels) {
    auto *r = new (std::nothrow) yieyu_restore();
    if (r == nullptr) return nullptr;
    if (!r->core.configure(sample_rate, channels)) {
        delete r;
        return nullptr;
    }
    return r;
}

extern "C" void yieyu_restore_destroy(yieyu_restore *r) { delete r; }

extern "C" int yieyu_restore_set_params(yieyu_restore *r, int declip_enabled,
                                        float declip_strength,
                                        int denoise_enabled,
                                        float denoise_strength) {
    return (r != nullptr &&
            r->core.setParams(declip_enabled != 0, declip_strength,
                              denoise_enabled != 0, denoise_strength))
               ? 1
               : 0;
}

extern "C" int yieyu_restore_declip_enabled(const yieyu_restore *r) {
    return (r != nullptr && r->core.declipEnabled()) ? 1 : 0;
}
extern "C" float yieyu_restore_declip_strength(const yieyu_restore *r) {
    return r != nullptr ? r->core.declipStrength() : 0.0f;
}
extern "C" int yieyu_restore_denoise_enabled(const yieyu_restore *r) {
    return (r != nullptr && r->core.denoiseEnabled()) ? 1 : 0;
}
extern "C" float yieyu_restore_denoise_strength(const yieyu_restore *r) {
    return r != nullptr ? r->core.denoiseStrength() : 0.0f;
}
extern "C" int yieyu_restore_active(const yieyu_restore *r) {
    return (r != nullptr && r->core.active()) ? 1 : 0;
}

extern "C" void yieyu_restore_reset(yieyu_restore *r) {
    if (r != nullptr) r->core.reset();
}

extern "C" int yieyu_restore_latency_frames(const yieyu_restore *r) {
    return r != nullptr ? r->core.latencyFrames() : -1;
}

extern "C" int yieyu_restore_channels(const yieyu_restore *r) {
    return r != nullptr ? r->core.channels() : 0;
}
extern "C" int yieyu_restore_sample_rate(const yieyu_restore *r) {
    return r != nullptr ? r->core.sampleRate() : 0;
}

extern "C" int yieyu_restore_process_i16(yieyu_restore *r, const int16_t *in,
                                         int16_t *out, int sample_count) {
    if (r == nullptr) return 0;
    return r->core.process_i16(in, out, sample_count);
}
