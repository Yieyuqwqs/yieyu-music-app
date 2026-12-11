#include "reverb_abi.h"

#include <atomic>
#include <cstring>
#include <new>

#include "reverb.h"

struct yieyu_reverb {
    yieyu::ReverbCore core;
    int channels = 2;
    std::atomic<int> reset_pending{0};
};

extern "C" yieyu_reverb *yieyu_reverb_create(int sample_rate, int channels) {
    if (sample_rate < 8000 || sample_rate > 192000) return nullptr;
    if (channels < 1 || channels > 8) return nullptr;
    auto *wrapper = new (std::nothrow) yieyu_reverb();
    if (wrapper == nullptr) return nullptr;
    try {
        if (!wrapper->core.configure(sample_rate, channels)) {
            delete wrapper;
            return nullptr;
        }
    } catch (...) {
        delete wrapper;
        return nullptr;
    }
    wrapper->channels = channels;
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
    if (r != nullptr) r->reset_pending.store(1);
}
extern "C" int yieyu_reverb_preset(yieyu_reverb *r) {
    if (r == nullptr) return 0;
    return r->core.preset();
}
extern "C" int yieyu_reverb_process_i16(yieyu_reverb *r, const int16_t *in,
                                        int16_t *out, int sample_count) {
    if (r == nullptr || in == nullptr || out == nullptr || sample_count <= 0) return 0;
    const int frames = sample_count / r->channels;
    const int tail = sample_count - frames * r->channels;
    if (r->reset_pending.exchange(0) != 0) r->core.reset();
    try {
        r->core.process_i16(in, out, frames * r->channels);
    } catch (...) {
        if (out != in) std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
        return frames;
    }
    if (tail > 0 && out != in) {
        std::memcpy(out + frames * r->channels, in + frames * r->channels,
                    (size_t) tail * sizeof(int16_t));
    }
    return frames;
}
