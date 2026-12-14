/** 空气感激励器的 C ABI 实现。内核（dsp/air.h）直接吃交错 PCM16，
 * 这一层只负责对象生命周期与参数转发，不做任何 DSP。 */
#include "air_abi.h"

#include "air.h"

#include <new>

struct yieyu_air {
    yieyu::air::AirCore core;
};

extern "C" yieyu_air *yieyu_air_create(int sample_rate, int channels) {
    auto *a = new (std::nothrow) yieyu_air();
    if (a == nullptr) return nullptr;
    if (!a->core.configure(sample_rate, channels)) {
        delete a;
        return nullptr;
    }
    return a;
}
extern "C" void yieyu_air_destroy(yieyu_air *a) { delete a; }
extern "C" int yieyu_air_set_params(yieyu_air *a, int enabled, float amount) {
    if (a == nullptr) return 0;
    return a->core.setParams(enabled != 0, amount) ? 1 : 0;
}
extern "C" int yieyu_air_enabled(const yieyu_air *a) {
    return (a != nullptr && a->core.enabled()) ? 1 : 0;
}
extern "C" void yieyu_air_reset(yieyu_air *a) {
    if (a != nullptr) a->core.reset();
}
extern "C" int yieyu_air_process_i16(yieyu_air *a, const int16_t *in,
                                     int16_t *out, int sample_count) {
    if (a == nullptr) return 0;
    return a->core.process_i16(in, out, sample_count);
}
