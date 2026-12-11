/**
 * 动态范围扩展器的 C ABI 实现。内核（dsp/expander.h）直接吃交错
 * PCM16，这一层只负责对象生命周期与参数转发，不做任何 DSP。
 */
#include "expander_abi.h"

#include "expander.h"

#include <new>

struct yieyu_expander {
    yieyu::expander::ExpanderCore core;
};

extern "C" yieyu_expander *yieyu_expander_create(int sample_rate,
                                                  int channels) {
    auto *e = new (std::nothrow) yieyu_expander();
    if (e == nullptr) return nullptr;
    if (!e->core.configure(sample_rate, channels)) {
        delete e;
        return nullptr;
    }
    return e;
}
extern "C" void yieyu_expander_destroy(yieyu_expander *e) { delete e; }
extern "C" void yieyu_expander_set_enabled(yieyu_expander *e, int enabled) {
    if (e != nullptr) e->core.setEnabled(enabled != 0);
}
extern "C" int yieyu_expander_enabled(const yieyu_expander *e) {
    return (e != nullptr && e->core.enabled()) ? 1 : 0;
}
extern "C" int yieyu_expander_set_params(yieyu_expander *e, int mode,
                                         float threshold_db, float ratio,
                                         float attack_ms, float release_ms) {
    if (e == nullptr) return 0;
    yieyu::expander::Params params;
    params.mode = mode;
    params.threshold_db = threshold_db;
    params.ratio = ratio;
    params.attack_ms = attack_ms;
    params.release_ms = release_ms;
    return e->core.setParams(params) ? 1 : 0;
}
extern "C" void yieyu_expander_reset(yieyu_expander *e) {
    if (e != nullptr) e->core.reset();
}
extern "C" int yieyu_expander_process_i16(yieyu_expander *e,
                                          const int16_t *in, int16_t *out,
                                          int sample_count) {
    if (e == nullptr) return 0;
    return e->core.process_i16(in, out, sample_count);
}
