#include "hrtf_abi.h"

#include <cstring>
#include <new>

#include "hrtf.h"

/* HRTF 内核状态非原子：abi 层互斥串行化 set_* /process（同 surround_abi）。 */
struct yieyu_hrtf {
    yieyu::HrtfCore core;
    int channels = 2;
};

extern "C" yieyu_hrtf *yieyu_hrtf_create(int sample_rate, int channels) {
    if (sample_rate < 8000 || sample_rate > 192000) return nullptr;
    if (channels != 2) return nullptr; /* 双耳渲染仅立体声 */
    auto *wrapper = new (std::nothrow) yieyu_hrtf();
    if (wrapper == nullptr) return nullptr;
    try {
        if (!wrapper->core.configure(sample_rate, channels)) {
            delete wrapper;
            return nullptr;   // 没有 SDK / 声道不符：如实失败
        }
    } catch (...) {
        delete wrapper;
        return nullptr;
    }
    wrapper->channels = channels;
    return wrapper;
}
extern "C" void yieyu_hrtf_destroy(yieyu_hrtf *h) { delete h; }
extern "C" void yieyu_hrtf_set_enabled(yieyu_hrtf *h, int on) {
    if (h == nullptr) return;
    h->core.set_enabled(on);
}
extern "C" void yieyu_hrtf_set_listener(yieyu_hrtf *h, const float *values) {
    if (h == nullptr || values == nullptr) return;
    h->core.set_listener(values);
}
extern "C" int yieyu_hrtf_process_i16(yieyu_hrtf *h, const int16_t *in, int16_t *out,
                                      int sample_count) {
    if (h == nullptr || in == nullptr || out == nullptr || sample_count <= 0) return 0;
    const int frames = sample_count / h->channels;
    const int tail = sample_count - frames * h->channels;
    try {
        h->core.process_i16(in, out, frames * h->channels);
    } catch (...) {
        if (out != in) std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
        return frames;
    }
    if (tail > 0 && out != in) {
        std::memcpy(out + frames * h->channels, in + frames * h->channels,
                    (size_t) tail * sizeof(int16_t));
    }
    return frames;
}
extern "C" int yieyu_hrtf_ready(yieyu_hrtf *h) {
    if (h == nullptr) return 0;
    return h->core.ready() ? 1 : 0;
}
extern "C" void yieyu_hrtf_debug(yieyu_hrtf *h, int *out, int count) {
    if (out == nullptr || count <= 0) return;
    if (h == nullptr) {
        for (int i = 0; i < count && i < 4; ++i) out[i] = 0;
        return;
    }
    const unsigned long long blocks = h->core.blocks_done();
    const int values[4] = {
        h->core.ready() ? 1 : 0,
        (int) (blocks > 2147483647ULL ? 2147483647ULL : blocks),
        h->core.last_diff(),
        h->core.sanitized_samples(),
    };
    for (int i = 0; i < count && i < 4; ++i) out[i] = values[i];
}
