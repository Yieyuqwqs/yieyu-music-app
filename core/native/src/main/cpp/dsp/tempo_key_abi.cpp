/* BPM + 调性检测 C ABI 薄壳（内核 tempo_key.h）。只做转发与空指针守卫。 */
#include "tempo_key_abi.h"

#include <new>

#include "tempo_key.h"

struct yieyu_tempo_key {
    yieyu::TempoKeyCore core;
};

namespace {
void fill_snapshot(const yieyu::TempoKeySnapshot &snap,
                   yieyu_tempo_key_snapshot *out) {
    out->bpm = snap.bpm;
    out->bpm_confidence = snap.bpm_confidence;
    out->key_pc = snap.key_pc;
    out->key_minor = snap.key_minor;
    out->key_confidence = snap.key_confidence;
    out->energy = snap.energy;
    out->analyzed_seconds = snap.analyzed_seconds;
    out->pulse_strength = snap.pulse_strength;
    out->pulse_age_seconds = snap.pulse_age_seconds;
    out->onset_count = snap.onset_count;
}
}  // namespace

extern "C" yieyu_tempo_key *yieyu_tempo_key_create(int sample_rate, int channels) {
    yieyu_tempo_key *h = new (std::nothrow) yieyu_tempo_key();
    if (h == nullptr) return nullptr;
    if (!h->core.configure(sample_rate, channels)) {
        delete h;
        return nullptr;
    }
    return h;
}

extern "C" void yieyu_tempo_key_destroy(yieyu_tempo_key *h) { delete h; }

extern "C" void yieyu_tempo_key_reset(yieyu_tempo_key *h) {
    if (h != nullptr) h->core.reset();
}

extern "C" void yieyu_tempo_key_set_accumulation(yieyu_tempo_key *h, int enabled) {
    if (h != nullptr) h->core.set_accumulation_enabled(enabled != 0);
}

extern "C" int yieyu_tempo_key_feed_i16(yieyu_tempo_key *h, const int16_t *pcm,
                                        int frames, int channels) {
    if (h == nullptr) return 0;
    try {
        return h->core.feed_i16(pcm, frames, channels);
    } catch (...) {
        return 0;
    }
}

extern "C" int yieyu_tempo_key_get_snapshot(yieyu_tempo_key *h,
                                            yieyu_tempo_key_snapshot *out) {
    if (h == nullptr || out == nullptr) return 0;
    try {
        const yieyu::TempoKeySnapshot snap = h->core.snapshot();
        fill_snapshot(snap, out);
        return 1;
    } catch (...) {
        return 0;
    }
}

extern "C" int yieyu_tempo_key_get_pulse(yieyu_tempo_key *h,
                                         yieyu_tempo_key_snapshot *out) {
    if (h == nullptr || out == nullptr) return 0;
    try {
        const yieyu::TempoKeySnapshot snap = h->core.pulse_snapshot();
        fill_snapshot(snap, out);
        return 1;
    } catch (...) {
        return 0;
    }
}

extern "C" int yieyu_tempo_key_get_chroma(yieyu_tempo_key *h, float *out_chroma,
                                          float *out_energy) {
    if (h == nullptr || out_chroma == nullptr || out_energy == nullptr) {
        return 0;
    }
    try {
        const yieyu::ChromaSnapshot snap = h->core.chroma_snapshot();
        for (int pc = 0; pc < 12; ++pc) out_chroma[pc] = snap.chroma[pc];
        *out_energy = snap.energy;
        return 1;
    } catch (...) {
        return 0;
    }
}
