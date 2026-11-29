#include "reverb_abi.h"

#include <new>

#include "reverb.h"

struct yieyu_reverb {
    yieyu::ReverbCore core;
};

extern "C" yieyu_reverb *yieyu_reverb_create(int sample_rate, int channels) {
    auto *wrapper = new (std::nothrow) yieyu_reverb();
    if (wrapper == nullptr) return nullptr;
    if (!wrapper->core.configure(sample_rate, channels)) {
        delete wrapper;
        return nullptr;
    }
    return wrapper;
}

extern "C" void yieyu_reverb_destroy(yieyu_reverb *r) { delete r; }

extern "C" void yieyu_reverb_set_preset(yieyu_reverb *r, int preset) {
    if (r != nullptr) r->core.set_preset(preset);
}

extern "C" void yieyu_reverb_set_wet(yieyu_reverb *r, float wet) {
    if (r != nullptr) r->core.set_wet(wet);
}

extern "C" void yieyu_reverb_set_enabled(yieyu_reverb *r, int on) {
    if (r != nullptr) r->core.set_enabled(on);
}

extern "C" void yieyu_reverb_reset(yieyu_reverb *r) {
    if (r != nullptr) r->core.reset();
}

extern "C" int yieyu_reverb_preset(yieyu_reverb *r) {
    if (r == nullptr) return 0;
    return r->core.preset();
}

extern "C" int yieyu_reverb_process_i16(yieyu_reverb *r, const int16_t *in, int16_t *out,
                                        int sample_count) {
    if (r == nullptr) return 0;
    return r->core.process_i16(in, out, sample_count);
}
