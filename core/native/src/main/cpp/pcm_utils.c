/* 纯 C99/C11 实现：简单的 PCM 处理，故意放在 .c 里 */
#include "audio_engine.h"

void yieyu_apply_gain(int16_t *pcm, int sample_count, float gain) {
    int i;
    if (pcm == 0 || sample_count <= 0 || gain == 1.0f) {
        return;
    }
    for (i = 0; i < sample_count; ++i) {
        float v = (float) pcm[i] * gain;
        if (v > 32767.0f) v = 32767.0f;
        if (v < -32768.0f) v = -32768.0f;
        pcm[i] = (int16_t) v;
    }
}

float yieyu_peak_level(const int16_t *pcm, int sample_count, int channels) {
    int peak = 0;
    int i;
    (void) channels;
    if (pcm == 0 || sample_count <= 0) {
        return 0.0f;
    }
    for (i = 0; i < sample_count; ++i) {
        int v = pcm[i] < 0 ? -pcm[i] : pcm[i];
        if (v > peak) peak = v;
    }
    return (float) peak / 32768.0f;
}
