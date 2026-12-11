/* 纯 C11 实现：PCM 增益 / 软限幅 / 峰值电平。故意放在 .c 里（C 与 C++ 共用的 ABI） */
#include "audio_engine.h"

#include <math.h>

/*
 * 增益净化（审查条目 13）：
 * NaN / ±Inf 增益一律回退为 1.0（不改样本），绝不能让 NaN 流进 float->int16
 * 转换（那是 UB），也不能让 0 * Inf = NaN 把整块打成未定义值。
 * 有限的 0 / 负增益是合法的数学增益（静音 / 反相），在这一层保留原义；
 * 会话层对 <=0 的增益另有回退策略（见 audio_session.cpp）。
 */
static int gain_is_usable(float gain) {
    return isfinite(gain) && gain != 1.0f;
}

/* 转换前兜底：NaN -> 0，越界钳到 int16 范围，之后才允许转 int16 */
static int16_t clamp_to_i16(float v) {
    if (!(v == v)) return 0;               /* NaN */
    if (v > 32767.0f) return 32767;        /* 含 +Inf */
    if (v < -32768.0f) return -32768;      /* 含 -Inf */
    return (int16_t) v;
}

void yieyu_apply_gain(int16_t *pcm, int sample_count, float gain) {
    int i;
    if (pcm == 0 || sample_count <= 0 || !gain_is_usable(gain)) {
        return;
    }
    for (i = 0; i < sample_count; ++i) {
        pcm[i] = clamp_to_i16((float) pcm[i] * gain);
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

    if (pcm == 0 || sample_count <= 0 || !gain_is_usable(gain)) {
        return;
    }

    for (i = 0; i < sample_count; ++i) {
        const float x = ((float) pcm[i] / 32768.0f) * gain;
        const float sign = x < 0.0f ? -1.0f : 1.0f;
        const float ax = x < 0.0f ? -x : x;
        float y;

        if (!(ax == ax)) {
            y = 0.0f;                      /* 理论上 gain 已净化，这里再兜一层 */
        } else if (ax <= knee) {
            y = x;
        } else if (!isfinite(ax)) {
            y = sign;                      /* 有限大增益把非零样本推到满量程 */
        } else {
            const float u = (ax - knee) / headroom;       /* 0..+inf */
            float t;
            if (u >= 8.0f) {
                /* u 很大时 u*u 会溢出成 Inf，t = Inf/Inf = NaN；
                 * tanh(8) 已约等于 1，直接取 1。 */
                t = 1.0f;
            } else {
                const float u2 = u * u;
                /* tanh(u) ≈ u(27+u²)/(27+9u²)，钳一下保证不越界 */
                t = u * (27.0f + u2) / (27.0f + 9.0f * u2);
                if (!(t == t) || t > 1.0f) t = 1.0f;
                if (t < 0.0f) t = 0.0f;
            }
            y = sign * (knee + headroom * t);
        }

        pcm[i] = clamp_to_i16(y * 32768.0f);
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
