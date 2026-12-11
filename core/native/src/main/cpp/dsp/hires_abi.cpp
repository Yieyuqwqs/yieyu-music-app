#include "hires_abi.h"

#include <new>

#include "hires.h"

struct yieyu_hires {
    yieyu::HiresCore core;
    int channels = 0;
};

extern "C" yieyu_hires *yieyu_hires_create(int in_rate, int channels, int out_rate) {
    if (in_rate < 8000 || in_rate > 384000) return nullptr;
    if (out_rate < 8000 || out_rate > 384000) return nullptr;
    if (channels < 1 || channels > 2) return nullptr;
    auto *wrapper = new (std::nothrow) yieyu_hires();
    if (wrapper == nullptr) return nullptr;
    try {
        if (!wrapper->core.configure(in_rate, channels, out_rate)) {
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
extern "C" void yieyu_hires_destroy(yieyu_hires *h) { delete h; }
extern "C" void yieyu_hires_reset(yieyu_hires *h) {
    if (h != nullptr) h->core.reset();
}
extern "C" int yieyu_hires_channels(yieyu_hires *h) {
    return h == nullptr ? 0 : h->channels;
}
extern "C" int yieyu_hires_max_frames(yieyu_hires *h, int in_frames) {
    if (h == nullptr || in_frames <= 0) return 0;
    /* 防 (double) 换算后回 int 溢出：输入帧数封顶 */
    if (in_frames > 1 << 24) return 0;
    return h->core.max_output_frames(in_frames);
}
extern "C" int yieyu_hires_process_i16(yieyu_hires *h, const int16_t *in, int in_frames,
                                       int16_t *out, int out_capacity_frames) {
    if (h == nullptr || in == nullptr || out == nullptr) return 0;
    if (in_frames <= 0 || out_capacity_frames <= 0) return 0;
    try {
        return h->core.process_i16(in, in_frames, out, out_capacity_frames);
    } catch (...) {
        return 0;
    }
}
extern "C" void yieyu_hires_debug(yieyu_hires *h, int *out, int count) {
    if (out == nullptr || count <= 0) return;
    if (h == nullptr) {
        for (int i = 0; i < count && i < 4; ++i) out[i] = 0;
        return;
    }
    const int values[4] = {
        h->core.ready() ? 1 : 0,
        h->core.phases(),
        h->core.in_rate(),
        h->core.out_rate(),
    };
    for (int i = 0; i < count && i < 4; ++i) out[i] = values[i];
}
