/**
 * 耳机校正 EQ 的 C ABI 实现：对象生命周期 + 参数转发，不做 DSP。
 */
#include "headphone_eq_abi.h"

#include "headphone_eq.h"

#include <new>

struct yieyu_headphone_eq {
    yieyu::headphone::HeadphoneEqCore core;
};

extern "C" int yieyu_headphone_eq_profile_count(void) {
    return yieyu::headphone::kProfileCount;
}

extern "C" const char *yieyu_headphone_eq_profile_name(int profile) {
    if (profile < 0 || profile >= yieyu::headphone::kProfileCount) return nullptr;
    return yieyu::headphone::kProfiles[profile].name;
}

extern "C" const char *yieyu_headphone_eq_profile_source(int profile) {
    if (profile < 0 || profile >= yieyu::headphone::kProfileCount) return nullptr;
    return yieyu::headphone::kProfiles[profile].source;
}

extern "C" yieyu_headphone_eq *yieyu_headphone_eq_create(int sample_rate, int channels) {
    auto *eq = new (std::nothrow) yieyu_headphone_eq();
    if (eq == nullptr) return nullptr;
    if (!eq->core.configure(sample_rate, channels)) {
        delete eq;
        return nullptr;
    }
    return eq;
}

extern "C" void yieyu_headphone_eq_destroy(yieyu_headphone_eq *eq) { delete eq; }

extern "C" void yieyu_headphone_eq_set_enabled(yieyu_headphone_eq *eq, int enabled) {
    if (eq != nullptr) eq->core.setEnabled(enabled != 0);
}

extern "C" int yieyu_headphone_eq_set_profile(yieyu_headphone_eq *eq, int profile) {
    return (eq != nullptr && eq->core.setProfile(profile)) ? 1 : 0;
}

extern "C" int yieyu_headphone_eq_set_strength(yieyu_headphone_eq *eq, float strength) {
    return (eq != nullptr && eq->core.setStrength(strength)) ? 1 : 0;
}

extern "C" int yieyu_headphone_eq_enabled(const yieyu_headphone_eq *eq) {
    return (eq != nullptr && eq->core.enabled()) ? 1 : 0;
}

extern "C" int yieyu_headphone_eq_profile(const yieyu_headphone_eq *eq) {
    return eq != nullptr ? eq->core.profile() : -1;
}

extern "C" float yieyu_headphone_eq_strength(const yieyu_headphone_eq *eq) {
    return eq != nullptr ? eq->core.strength() : 0.0f;
}

extern "C" void yieyu_headphone_eq_reset(yieyu_headphone_eq *eq) {
    if (eq != nullptr) eq->core.reset();
}

extern "C" int yieyu_headphone_eq_process_i16(yieyu_headphone_eq *eq, const int16_t *in,
                                              int16_t *out, int sample_count) {
    if (eq == nullptr) return 0;
    return eq->core.process_i16(in, out, sample_count);
}
