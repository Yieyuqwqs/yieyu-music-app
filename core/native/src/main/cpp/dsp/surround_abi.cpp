#include "surround_abi.h"

#include <cstring>
#include <new>

#include "surround.h"

/* 内核参数为原子量、reset 延迟到 process 块首执行，abi 层无需加锁；
 * destroy 时不得有并发 process（会话层用 shared_ptr 快照保证）。 */
struct yieyu_surround {
    yieyu::SurroundCore core;
    int channels = 2;
};

extern "C" yieyu_surround *yieyu_surround_create(int sample_rate, int channels) {
    if (sample_rate < 8000 || sample_rate > 192000) return nullptr;
    if (channels < 1 || channels > 8) return nullptr;
    auto *wrapper = new (std::nothrow) yieyu_surround();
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
extern "C" void yieyu_surround_destroy(yieyu_surround *s) { delete s; }
extern "C" void yieyu_surround_set_mode(yieyu_surround *s, int mode) {
    if (s == nullptr) return;
    s->core.set_mode(mode);
}
extern "C" void yieyu_surround_set_amount(yieyu_surround *s, float amount) {
    if (s == nullptr) return;
    s->core.set_amount(amount);
}
extern "C" void yieyu_surround_set_speed(yieyu_surround *s, float hz) {
    if (s == nullptr) return;
    s->core.set_speed(hz);
}
extern "C" void yieyu_surround_set_enabled(yieyu_surround *s, int on) {
    if (s == nullptr) return;
    s->core.set_enabled(on);
}
extern "C" void yieyu_surround_reset(yieyu_surround *s) {
    if (s == nullptr) return;
    s->core.reset();
}
extern "C" int yieyu_surround_process_i16(yieyu_surround *s, const int16_t *in,
                                          int16_t *out, int sample_count) {
    if (s == nullptr || in == nullptr || out == nullptr || sample_count <= 0) return 0;
    const int frames = sample_count / s->channels;
    const int tail = sample_count - frames * s->channels;
    try {
        s->core.process_i16(in, out, frames * s->channels);
    } catch (...) {
        if (out != in) std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
        return frames;
    }
    if (tail > 0 && out != in) {
        std::memcpy(out + frames * s->channels, in + frames * s->channels,
                    (size_t) tail * sizeof(int16_t));
    }
    return frames;
}
