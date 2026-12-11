/**
 * Crossfeed 的 C ABI 实现：对象生命周期 + 参数转发，不做 DSP。
 */
#include "crossfeed_abi.h"

#include "crossfeed.h"

#include <new>

struct yieyu_crossfeed {
    yieyu::crossfeed::CrossfeedCore core;
};

extern "C" yieyu_crossfeed *yieyu_crossfeed_create(int sample_rate, int channels) {
    auto *cf = new (std::nothrow) yieyu_crossfeed();
    if (cf == nullptr) return nullptr;
    if (!cf->core.configure(sample_rate, channels)) {
        delete cf;
        return nullptr;
    }
    return cf;
}

extern "C" void yieyu_crossfeed_destroy(yieyu_crossfeed *cf) { delete cf; }

extern "C" int yieyu_crossfeed_set_strength(yieyu_crossfeed *cf, float strength) {
    return (cf != nullptr && cf->core.setStrength(strength)) ? 1 : 0;
}

extern "C" float yieyu_crossfeed_strength(const yieyu_crossfeed *cf) {
    return cf != nullptr ? cf->core.strength() : 0.0f;
}

extern "C" void yieyu_crossfeed_reset(yieyu_crossfeed *cf) {
    if (cf != nullptr) cf->core.reset();
}

extern "C" int yieyu_crossfeed_delay_samples(const yieyu_crossfeed *cf) {
    return cf != nullptr ? cf->core.delaySamples() : -1;
}

extern "C" int yieyu_crossfeed_process_i16(yieyu_crossfeed *cf, const int16_t *in,
                                           int16_t *out, int sample_count) {
    if (cf == nullptr) return 0;
    return cf->core.process_i16(in, out, sample_count);
}
