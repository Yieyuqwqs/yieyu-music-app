#include "hrtf_abi.h"

#include <new>

#include "hrtf.h"

struct yieyu_hrtf {
    yieyu::HrtfCore core;
};

extern "C" yieyu_hrtf *yieyu_hrtf_create(int sample_rate, int channels) {
    auto *wrapper = new (std::nothrow) yieyu_hrtf();
    if (wrapper == nullptr) return nullptr;
    if (!wrapper->core.configure(sample_rate, channels)) {
        delete wrapper;
        return nullptr;   // 没有 SDK / 声道不符：如实失败
    }
    return wrapper;
}

extern "C" void yieyu_hrtf_destroy(yieyu_hrtf *h) { delete h; }

extern "C" void yieyu_hrtf_set_enabled(yieyu_hrtf *h, int on) {
    if (h != nullptr) h->core.set_enabled(on);
}

extern "C" void yieyu_hrtf_set_listener(yieyu_hrtf *h, const float *values) {
    if (h != nullptr) h->core.set_listener(values);
}

extern "C" int yieyu_hrtf_process_i16(yieyu_hrtf *h, const int16_t *in, int16_t *out, int sample_count) {
    if (h == nullptr) return 0;
    return h->core.process_i16(in, out, sample_count);
}

extern "C" int yieyu_hrtf_ready(yieyu_hrtf *h) {
    if (h == nullptr) return 0;
    return h->core.ready() ? 1 : 0;
}

extern "C" void yieyu_hrtf_debug(yieyu_hrtf *h, int *out, int count) {
    if (h == nullptr || out == nullptr || count <= 0) return;
    const unsigned long long blocks = h->core.blocks_done();
    const int values[4] = {
        h->core.ready() ? 1 : 0,
        (int) (blocks > 2147483647ULL ? 2147483647ULL : blocks),
        h->core.last_diff(),
        h->core.sanitized_samples(),
    };
    for (int i = 0; i < count && i < 4; ++i) out[i] = values[i];
}
