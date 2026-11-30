#include "lossless_probe_abi.h"

#include <new>

#include "lossless_probe.h"

struct yieyu_lossless {
    yieyu::LosslessProbe probe;
    explicit yieyu_lossless(int rate, int channels, int fft_size)
        : probe(rate, channels, fft_size) {}
};

extern "C" yieyu_lossless *yieyu_lossless_create(int sample_rate, int channels, int fft_size) {
    if (sample_rate < 8000 || sample_rate > 768000) return nullptr;
    if (channels < 1 || channels > 8) return nullptr;
    return new (std::nothrow) yieyu_lossless(sample_rate, channels, fft_size);
}

extern "C" void yieyu_lossless_destroy(yieyu_lossless *probe) { delete probe; }

extern "C" void yieyu_lossless_reset(yieyu_lossless *probe) {
    if (probe != nullptr) probe->probe.reset();
}

extern "C" void yieyu_lossless_feed(yieyu_lossless *probe, const int16_t *pcm,
                                    int sample_count, int channels) {
    if (probe == nullptr || pcm == nullptr || sample_count <= 0) return;
    probe->probe.feed(pcm, sample_count, channels);
}

extern "C" int yieyu_lossless_drain(yieyu_lossless *probe, int max_frames) {
    if (probe == nullptr) return 0;
    if (max_frames <= 0) max_frames = 1;
    return probe->probe.drain(max_frames);
}

extern "C" int yieyu_lossless_report(const yieyu_lossless *probe, double *out, int capacity) {
    if (probe == nullptr || out == nullptr || capacity < YIEYU_LOSSLESS_SLOTS) return 0;
    const yieyu::LosslessReport report = probe->probe.report();
    out[0] = report.cutoff_hz;
    out[1] = report.level_db;
    out[2] = report.confidence;
    out[3] = (double) report.verdict;
    out[4] = (double) report.frames;
    out[5] = report.seconds;
    return YIEYU_LOSSLESS_SLOTS;
}
