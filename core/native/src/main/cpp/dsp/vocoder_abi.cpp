/**
 * 高质量变调/变速（相位声码器）的 C ABI 实现。
 * 内核（dsp/vocoder.h）直接吃交错 PCM16，这一层只负责对象生命周期
 * 与参数转发，不做任何 DSP。
 */
#include "vocoder_abi.h"

#include "vocoder.h"

#include <new>

struct yieyu_vocoder {
    yieyu::vocoder::VocoderCore core;
};

extern "C" yieyu_vocoder *yieyu_vocoder_create(int sample_rate, int channels) {
    auto *v = new (std::nothrow) yieyu_vocoder();
    if (v == nullptr) return nullptr;
    if (!v->core.configure(sample_rate, channels)) {
        delete v;
        return nullptr;
    }
    return v;
}
extern "C" void yieyu_vocoder_destroy(yieyu_vocoder *v) { delete v; }
extern "C" int yieyu_vocoder_channels(const yieyu_vocoder *v) {
    return v != nullptr ? v->core.channels() : 0;
}
extern "C" int yieyu_vocoder_set_speed_pitch(yieyu_vocoder *v, float speed,
                                             float pitch_ratio) {
    return (v != nullptr && v->core.setSpeedPitch(speed, pitch_ratio)) ? 1 : 0;
}
extern "C" float yieyu_vocoder_speed(const yieyu_vocoder *v) {
    return v != nullptr ? v->core.speed() : 1.0f;
}
extern "C" float yieyu_vocoder_pitch_ratio(const yieyu_vocoder *v) {
    return v != nullptr ? v->core.pitchRatio() : 1.0f;
}
extern "C" int yieyu_vocoder_is_neutral(const yieyu_vocoder *v) {
    return (v == nullptr || v->core.isNeutral()) ? 1 : 0;
}
extern "C" void yieyu_vocoder_reset(yieyu_vocoder *v) {
    if (v != nullptr) v->core.reset();
}
extern "C" void yieyu_vocoder_finish(yieyu_vocoder *v) {
    if (v != nullptr) v->core.finish();
}
extern "C" int yieyu_vocoder_ended(const yieyu_vocoder *v) {
    return (v == nullptr || v->core.ended()) ? 1 : 0;
}
extern "C" int yieyu_vocoder_latency_frames(const yieyu_vocoder *v) {
    return v != nullptr ? v->core.latencyFrames() : -1;
}
extern "C" int yieyu_vocoder_push_i16(yieyu_vocoder *v, const int16_t *in,
                                      int frames) {
    if (v == nullptr) return 0;
    return v->core.push_i16(in, frames);
}
extern "C" int yieyu_vocoder_pull_i16(yieyu_vocoder *v, int16_t *out,
                                      int max_frames) {
    if (v == nullptr) return 0;
    return v->core.pull_i16(out, max_frames);
}
extern "C" int yieyu_vocoder_available_frames(const yieyu_vocoder *v) {
    return v != nullptr ? v->core.availableFrames() : 0;
}
