#include "lossless_abi.h"

#include <new>

#include "lossless.h"

struct yieyu_lossless {
    yieyu::LosslessCore core;
};

extern "C" yieyu_lossless *yieyu_lossless_create(int sample_rate) {
    if (sample_rate < 8000 || sample_rate > 384000) return nullptr;
    auto *wrapper = new (std::nothrow) yieyu_lossless();
    if (wrapper == nullptr) return nullptr;
    try {
        if (!wrapper->core.configure(sample_rate)) {
            delete wrapper;
            return nullptr;
        }
    } catch (...) {
        delete wrapper;
        return nullptr;
    }
    return wrapper;
}

extern "C" void yieyu_lossless_destroy(yieyu_lossless *h) { delete h; }

extern "C" void yieyu_lossless_reset(yieyu_lossless *h) {
    if (h != nullptr) h->core.reset();
}

extern "C" int yieyu_lossless_sample_rate(yieyu_lossless *h) {
    return h == nullptr ? 0 : h->core.sample_rate();
}

extern "C" int yieyu_lossless_feed_i16(yieyu_lossless *h, const int16_t *pcm, int frames,
                                       int channels) {
    if (h == nullptr || pcm == nullptr || frames <= 0) return 0;
    if (channels < 1 || channels > 2) return 0;
    try {
        return h->core.feed_i16(pcm, frames, channels);
    } catch (...) {
        return 0;
    }
}

extern "C" int yieyu_lossless_get_report(yieyu_lossless *h, yieyu_lossless_report *out) {
    if (out == nullptr) return YIEYU_LOSSLESS_UNKNOWN;
    *out = yieyu_lossless_report{};
    if (h == nullptr) return YIEYU_LOSSLESS_UNKNOWN;
    try {
        const yieyu::LosslessReport r = h->core.report();
        out->cutoff_hz = r.cutoff_hz;
        out->drop_db = r.drop_db;
        out->confidence = r.confidence;
        out->verdict = (int) r.verdict;
        out->analyzed_seconds = r.analyzed_seconds;
        return out->verdict;
    } catch (...) {
        return YIEYU_LOSSLESS_UNKNOWN;
    }
}
