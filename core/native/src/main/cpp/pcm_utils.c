/* 纯 C11 实现：PCM 增益 / 软限幅 / 峰值电平。故意放在 .c 里（C 与 C++ 共用的 ABI） */
#include "audio_engine.h"

#include <math.h>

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

/**
 * 带「软膝」的增益：0.8 满量程以内保持精确线性，超过后按有理曲线压缩。
 *
 * 旧的硬钳位在 gain > 1 时会把波形直接削平 —— 听感是刺耳的失真。
 * 这里用 Pade 近似的 tanh（不需要 libm 的 tanh，单样本只有几次乘除），
 * 既能明显抬高音量，又不会切出方波。
 */
void yieyu_apply_gain_soft(int16_t *pcm, int sample_count, float gain) {
    const float knee = 0.8f;          /* 0.8 之前完全线性 */
    const float headroom = 1.0f - knee;
    int i;

    if (pcm == 0 || sample_count <= 0 || gain == 1.0f) {
        return;
    }

    for (i = 0; i < sample_count; ++i) {
        const float x = ((float) pcm[i] / 32768.0f) * gain;
        const float sign = x < 0.0f ? -1.0f : 1.0f;
        const float ax = x < 0.0f ? -x : x;
        float y;

        if (ax <= knee) {
            y = x;
        } else {
            const float u = (ax - knee) / headroom;       /* 0..+inf */
            const float u2 = u * u;
            /* tanh(u) ≈ u(27+u²)/(27+9u²)，钳一下保证不越界 */
            float t = u * (27.0f + u2) / (27.0f + 9.0f * u2);
            if (t > 1.0f) t = 1.0f;
            y = sign * (knee + headroom * t);
        }

        {
            float s = y * 32768.0f;
            if (s > 32767.0f) s = 32767.0f;
            if (s < -32768.0f) s = -32768.0f;
            pcm[i] = (int16_t) s;
        }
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
