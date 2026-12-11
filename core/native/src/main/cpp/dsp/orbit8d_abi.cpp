/**
 * 8D 旋转的 C ABI 实现：对象生命周期 + 参数转发，不做 DSP。
 */
#include "orbit8d_abi.h"

#include "orbit8d.h"

#include <new>

struct yieyu_orbit8d {
    yieyu::orbit8d::Orbit8dCore core;
};

extern "C" yieyu_orbit8d *yieyu_orbit8d_create(int sample_rate, int channels) {
    auto *o = new (std::nothrow) yieyu_orbit8d();
    if (o == nullptr) return nullptr;
    if (!o->core.configure(sample_rate, channels)) {
        delete o;
        return nullptr;
    }
    return o;
}

extern "C" void yieyu_orbit8d_destroy(yieyu_orbit8d *o) { delete o; }

extern "C" int yieyu_orbit8d_set_strength(yieyu_orbit8d *o, float strength) {
    return (o != nullptr && o->core.setStrength(strength)) ? 1 : 0;
}

extern "C" int yieyu_orbit8d_set_speed(yieyu_orbit8d *o, float hz) {
    return (o != nullptr && o->core.setSpeed(hz)) ? 1 : 0;
}

extern "C" float yieyu_orbit8d_strength(const yieyu_orbit8d *o) {
    return o != nullptr ? o->core.strength() : 0.0f;
}

extern "C" float yieyu_orbit8d_speed(const yieyu_orbit8d *o) {
    return o != nullptr ? o->core.speed() : 0.0f;
}

extern "C" void yieyu_orbit8d_reset(yieyu_orbit8d *o) {
    if (o != nullptr) o->core.reset();
}

extern "C" int yieyu_orbit8d_process_i16(yieyu_orbit8d *o, const int16_t *in,
                                         int16_t *out, int sample_count) {
    if (o == nullptr) return 0;
    return o->core.process_i16(in, out, sample_count);
}
