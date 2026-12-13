/**
 * 节拍器的 C ABI 实现：对象生命周期 + 参数转发，不做 DSP。
 */
#include "metronome_abi.h"

#include "metronome.h"

#include <new>

struct yieyu_metronome {
    yieyu::metronome::MetronomeCore core;
};

extern "C" yieyu_metronome *yieyu_metronome_create(int sample_rate,
                                                   int channels) {
    auto *m = new (std::nothrow) yieyu_metronome();
    if (m == nullptr) return nullptr;
    if (!m->core.configure(sample_rate, channels)) {
        delete m;
        return nullptr;
    }
    return m;
}

extern "C" void yieyu_metronome_destroy(yieyu_metronome *m) { delete m; }
extern "C" int yieyu_metronome_channels(const yieyu_metronome *m) {
    return m != nullptr ? m->core.channels() : 0;
}

extern "C" int yieyu_metronome_set_bpm(yieyu_metronome *m, float bpm) {
    return (m != nullptr && m->core.setBpm(bpm)) ? 1 : 0;
}

extern "C" int yieyu_metronome_set_beats(yieyu_metronome *m, int beats_per_bar,
                                         int accent_mask) {
    return (m != nullptr && m->core.setBeatsPerBar(beats_per_bar, accent_mask))
               ? 1
               : 0;
}

extern "C" int yieyu_metronome_set_volume(yieyu_metronome *m, float volume) {
    return (m != nullptr && m->core.setVolume(volume)) ? 1 : 0;
}

extern "C" void yieyu_metronome_start(yieyu_metronome *m) {
    if (m != nullptr) m->core.start();
}

extern "C" void yieyu_metronome_stop(yieyu_metronome *m) {
    if (m != nullptr) m->core.stop();
}

extern "C" int yieyu_metronome_render_i16(yieyu_metronome *m, int16_t *out,
                                          int frames) {
    if (m == nullptr) return 0;
    return m->core.render_i16(out, frames);
}

extern "C" void yieyu_metronome_beat_state(yieyu_metronome *m, float *out,
                                           int count) {
    if (m == nullptr || out == nullptr || count < 3) return;
    out[0] = (float) m->core.beatInBar();
    out[1] = m->core.beatPhase();
    out[2] = (float) m->core.totalBeats();
}
