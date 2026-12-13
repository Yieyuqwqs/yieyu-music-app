#include "loudness_abi.h"

#include <new>

#include "loudness.h"

/*
 * 这一层只做会话对象的生死与参数转发：内核 loudness.h 已是
 * 交错 PCM16 进、struct 出，不需要额外的搬运缓冲。
 * create 用 new(nothrow) 真正构造（内核含 std::atomic 成员，
 * calloc 清零不构造是 eq31_abi 踩过的坑，这里不重蹈）。
 */
struct yieyu_loudness {
    yieyu::LoudnessCore core;
};

extern "C" yieyu_loudness *yieyu_loudness_create(int sample_rate, int channels) {
    yieyu_loudness *meter = new (std::nothrow) yieyu_loudness();
    if (meter == nullptr) return nullptr;
    try {
        if (!meter->core.configure(sample_rate, channels)) {
            delete meter;
            return nullptr;
        }
    } catch (...) {
        delete meter;
        return nullptr;
    }
    return meter;
}

extern "C" void yieyu_loudness_destroy(yieyu_loudness *meter) { delete meter; }
extern "C" int yieyu_loudness_channels(const yieyu_loudness *meter) {
    return meter != nullptr ? meter->core.channels() : 0;
}

extern "C" void yieyu_loudness_reset(yieyu_loudness *meter) {
    if (meter != nullptr) meter->core.request_reset();
}

extern "C" int yieyu_loudness_feed_i16(yieyu_loudness *meter, const int16_t *in,
                                       int frame_count) {
    if (meter == nullptr) return 0;
    return meter->core.feed_i16(in, frame_count);
}

extern "C" int yieyu_loudness_get_snapshot(yieyu_loudness *meter,
                                           yieyu_loudness_snapshot *out) {
    if (meter == nullptr || out == nullptr) return 0;
    const yieyu::LoudnessSnapshot snap = meter->core.snapshot();
    out->momentary_lufs = snap.momentary_lufs;
    out->short_term_lufs = snap.short_term_lufs;
    out->integrated_lufs = snap.integrated_lufs;
    out->true_peak_dbtp = snap.true_peak_dbtp;
    out->sample_peak_dbfs = snap.sample_peak_dbfs;
    out->duration_seconds = snap.duration_seconds;
    out->frames = snap.frames;
    out->gated_blocks = snap.gated_blocks;
    return 1;
}
