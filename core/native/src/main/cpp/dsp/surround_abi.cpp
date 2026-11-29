#include "surround_abi.h"

#include <new>

#include "surround.h"

struct yieyu_surround {
    yieyu::SurroundCore core;
};

extern "C" yieyu_surround *yieyu_surround_create(int sample_rate, int channels) {
    auto *wrapper = new (std::nothrow) yieyu_surround();
    if (wrapper == nullptr) return nullptr;
    if (!wrapper->core.configure(sample_rate, channels)) {
        delete wrapper;
        return nullptr;
    }
    return wrapper;
}

extern "C" void yieyu_surround_destroy(yieyu_surround *s) { delete s; }

extern "C" void yieyu_surround_set_mode(yieyu_surround *s, int mode) {
    if (s != nullptr) s->core.set_mode(mode);
}

extern "C" void yieyu_surround_set_amount(yieyu_surround *s, float amount) {
    if (s != nullptr) s->core.set_amount(amount);
}

extern "C" void yieyu_surround_set_speed(yieyu_surround *s, float hz) {
    if (s != nullptr) s->core.set_speed(hz);
}

extern "C" void yieyu_surround_set_enabled(yieyu_surround *s, int on) {
    if (s != nullptr) s->core.set_enabled(on);
}

extern "C" void yieyu_surround_reset(yieyu_surround *s) {
    if (s != nullptr) s->core.reset();
}

extern "C" int yieyu_surround_process_i16(yieyu_surround *s, const int16_t *in, int16_t *out,
                                         int sample_count) {
    if (s == nullptr) return 0;
    return s->core.process_i16(in, out, sample_count);
}
