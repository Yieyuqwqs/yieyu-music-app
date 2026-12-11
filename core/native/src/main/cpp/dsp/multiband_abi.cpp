/**
 * 四段压缩 + 激励器的 C ABI 实现。内核（dsp/multiband.h）直接吃交错
 * PCM16，这一层只负责对象生命周期与参数转发，不做任何 DSP。
 */
#include "multiband_abi.h"

#include "multiband.h"

#include <new>

struct yieyu_multiband {
    yieyu::multiband::MultibandCore core;
};

namespace {
bool readParams(const float *gain_db, const float *threshold_db,
                const float *ratio, float exciter,
                yieyu::multiband::Params *out) {
    if (gain_db == nullptr || threshold_db == nullptr || ratio == nullptr) {
        return false;
    }
    for (int b = 0; b < yieyu::multiband::kBands; ++b) {
        out->gain_db[b] = gain_db[b];
        out->threshold_db[b] = threshold_db[b];
        out->ratio[b] = ratio[b];
    }
    out->exciter = exciter;
    return true;
}
void writeParams(const yieyu::multiband::Params &params, float *gain_db,
                 float *threshold_db, float *ratio, float *exciter_out) {
    for (int b = 0; b < yieyu::multiband::kBands; ++b) {
        gain_db[b] = params.gain_db[b];
        threshold_db[b] = params.threshold_db[b];
        ratio[b] = params.ratio[b];
    }
    if (exciter_out != nullptr) *exciter_out = params.exciter;
}
}  // namespace

extern "C" yieyu_multiband *yieyu_multiband_create(int sample_rate,
                                                    int channels) {
    auto *m = new (std::nothrow) yieyu_multiband();
    if (m == nullptr) return nullptr;
    if (!m->core.configure(sample_rate, channels)) {
        delete m;
        return nullptr;
    }
    return m;
}
extern "C" void yieyu_multiband_destroy(yieyu_multiband *m) { delete m; }
extern "C" void yieyu_multiband_set_enabled(yieyu_multiband *m, int enabled) {
    if (m != nullptr) m->core.setEnabled(enabled != 0);
}
extern "C" int yieyu_multiband_enabled(const yieyu_multiband *m) {
    return (m != nullptr && m->core.enabled()) ? 1 : 0;
}
extern "C" int yieyu_multiband_set_params(yieyu_multiband *m,
                                          const float *gain_db,
                                          const float *threshold_db,
                                          const float *ratio, float exciter) {
    if (m == nullptr) return 0;
    yieyu::multiband::Params params;
    if (!readParams(gain_db, threshold_db, ratio, exciter, &params)) return 0;
    return m->core.setParams(params) ? 1 : 0;
}
extern "C" int yieyu_multiband_preset_params(int preset, float *gain_db,
                                             float *threshold_db, float *ratio,
                                             float *exciter_out) {
    if (gain_db == nullptr || threshold_db == nullptr || ratio == nullptr) {
        return 0;
    }
    yieyu::multiband::Params params;
    if (!yieyu::multiband::presetParams(preset, &params)) return 0;
    writeParams(params, gain_db, threshold_db, ratio, exciter_out);
    return 1;
}
extern "C" void yieyu_multiband_reset(yieyu_multiband *m) {
    if (m != nullptr) m->core.reset();
}
extern "C" float yieyu_multiband_crossover_hz(const yieyu_multiband *m,
                                              int index) {
    return m != nullptr ? m->core.crossoverHz(index) : 0.0f;
}
extern "C" int yieyu_multiband_process_i16(yieyu_multiband *m,
                                           const int16_t *in, int16_t *out,
                                           int sample_count) {
    if (m == nullptr) return 0;
    return m->core.process_i16(in, out, sample_count);
}
