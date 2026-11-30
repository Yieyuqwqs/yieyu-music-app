#include "hires_abi.h"

#include <new>

#include "hires.h"

struct yieyu_hires {
    yieyu::HiresCore core;
};

extern "C" yieyu_hires *yieyu_hires_create(int in_rate, int channels, int out_rate) {
    auto *wrapper = new (std::nothrow) yieyu_hires();
    if (wrapper == nullptr) return nullptr;
    if (!wrapper->core.configure(in_rate, channels, out_rate)) {
        delete wrapper;
        return nullptr;
    }
    return wrapper;
}

extern "C" void yieyu_hires_destroy(yieyu_hires *h) { delete h; }

extern "C" void yieyu_hires_reset(yieyu_hires *h) {
    if (h != nullptr) h->core.reset();
}

extern "C" int yieyu_hires_max_frames(yieyu_hires *h, int in_frames) {
    if (h == nullptr) return 0;
    return h->core.max_output_frames(in_frames);
}

extern "C" int yieyu_hires_process_i16(yieyu_hires *h, const int16_t *in, int in_frames,
                                       int16_t *out, int out_capacity_frames) {
    if (h == nullptr) return 0;
    return h->core.process_i16(in, in_frames, out, out_capacity_frames);
}

extern "C" void yieyu_hires_debug(yieyu_hires *h, int *out, int count) {
    if (h == nullptr || out == nullptr || count <= 0) return;
    const int values[4] = {
        h->core.ready() ? 1 : 0,
        h->core.phases(),
        h->core.in_rate(),
        h->core.out_rate(),
    };
    for (int i = 0; i < count && i < 4; ++i) out[i] = values[i];
}
