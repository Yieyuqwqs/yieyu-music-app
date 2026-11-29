/*
 * 会话式音频处理（P3）。
 *
 * 设计来自 Yieyu-music-lxsp/android/sound-effects 的 VisualizerTap：
 * **音频线程不要在回调里做 FFT**。这里把职责切成两半：
 *
 *   音频线程  yieyu_process_block → 可选增益 + 环形缓冲 + 统计（无分支、无分配）
 *   UI 线程   yieyu_analyze_bins  → 取最近一帧做 FFT + 分带
 *
 * 同时把"抽头不吃声音"写成硬保证：apply_gain = 0 时只做一次 memcpy，
 * 不存在任何会改动样本的代码路径。
 */
#include "audio_engine.h"

#include <math.h>
#include <stdlib.h>
#include <string.h>

struct yieyu_session {
    int sample_rate;
    int channels;
    int fft_size;
    int bin_count;
    int ring_capacity;
    int16_t *ring;      /* 单声道混音后的样本（环形） */
    int ring_write;
    unsigned long long written;
    int16_t *fft_block; /* fft_size 个样本，分析时用来把环形窗口拉平 */
    unsigned long long analyzed;
};

static int yieyu_round_pow2(int value) {
    int power = 1;
    if (value <= 1) return 1;
    while (power < value && power < (1 << 20)) power <<= 1;
    return power;
}

extern "C" yieyu_session *yieyu_session_create(int sample_rate, int channels, int fft_size, int bin_count) {
    yieyu_session *session;
    int capacity;

    if (sample_rate <= 0 || channels <= 0 || bin_count <= 0) return NULL;

    session = (yieyu_session *) calloc(1, sizeof(yieyu_session));
    if (session == NULL) return NULL;

    session->sample_rate = sample_rate;
    session->channels = channels;
    session->fft_size = yieyu_round_pow2(fft_size > 0 ? fft_size : 1024);
    session->bin_count = bin_count;

    /* 环形缓冲至少能装下两帧，否则 analyze 永远取不到完整窗口 */
    capacity = YIEYU_SESSION_RING_CAPACITY;
    if (capacity < session->fft_size * 2) capacity = session->fft_size * 2;

    session->ring = (int16_t *) calloc((size_t) capacity, sizeof(int16_t));
    session->fft_block = (int16_t *) calloc((size_t) session->fft_size, sizeof(int16_t));
    if (session->ring == NULL || session->fft_block == NULL) {
        free(session->ring);
        free(session->fft_block);
        free(session);
        return NULL;
    }
    session->ring_capacity = capacity;
    return session;
}

extern "C" void yieyu_session_destroy(yieyu_session *session) {
    if (session == NULL) return;
    free(session->ring);
    free(session->fft_block);
    free(session);
}

extern "C" void yieyu_process_block(yieyu_session *session,
                                    const int16_t *in, int sample_count,
                                    int16_t *out,
                                    float gain, int apply_gain,
                                    yieyu_block_stats *stats) {
    int channels;
    int frames;
    int index;
    int write;
    long long peak;
    double energy;
    int nonzero;

    if (stats != NULL) {
        stats->peak = 0.0f;
        stats->rms = 0.0f;
        stats->silent = 1;
        stats->samples = 0;
    }
    if (session == NULL || in == NULL || sample_count <= 0) return;

    /* 1) 输出。apply_gain = 0 时只有 memcpy —— 这条路径不可能把声音改坏。 */
    if (out != NULL) {
        memcpy(out, in, (size_t) sample_count * sizeof(int16_t));
        if (apply_gain != 0) {
            float safe_gain = gain > 0.0f ? gain : 0.0f;
            if (safe_gain > 1.0f) {
                yieyu_apply_gain_soft(out, sample_count, safe_gain);
            } else if (safe_gain < 1.0f) {
                yieyu_apply_gain(out, sample_count, safe_gain);
            }
        }
    }

    /* 2) 统计 + 环形缓冲。音频线程上就这么多活儿。 */
    channels = session->channels > 0 ? session->channels : 1;
    frames = sample_count / channels;
    peak = 0;
    energy = 0.0;
    nonzero = 0;
    write = session->ring_write;

    for (index = 0; index < frames; ++index) {
        int base = index * channels;
        long mix = 0;
        int channel;
        for (channel = 0; channel < channels; ++channel) {
            int16_t value = in[base + channel];
            long magnitude = value < 0 ? -(long) value : (long) value;
            if (magnitude > peak) peak = magnitude;
            if (value != 0) nonzero = 1;
            mix += value;
        }
        mix /= channels;
        energy += (double) mix * (double) mix;
        session->ring[write] = (int16_t) mix;
        if (++write >= session->ring_capacity) write = 0;
    }

    session->ring_write = write;
    session->written += (unsigned long long) frames;

    if (stats != NULL) {
        stats->samples = sample_count;
        stats->peak = (float) ((double) peak / 32768.0);
        stats->rms = frames > 0 ? (float) (sqrt(energy / (double) frames) / 32768.0) : 0.0f;
        stats->silent = nonzero != 0 ? 0 : 1;
    }
}

extern "C" int yieyu_analyze_bins(yieyu_session *session, float *out_bins, int max_bins) {
    int need;
    int start;
    int index;
    int bins;

    if (session == NULL || out_bins == NULL || max_bins <= 0) return 0;
    /* 没有新数据就别重复算：UI 每帧轮询也不会白烧 CPU */
    if (session->written == session->analyzed) return 0;

    need = session->fft_size;
    if (session->written < (unsigned long long) need) {
        session->analyzed = session->written;
        return 0;
    }

    start = session->ring_write - need;
    while (start < 0) start += session->ring_capacity;

    for (index = 0; index < need; ++index) {
        int at = start + index;
        if (at >= session->ring_capacity) at -= session->ring_capacity;
        session->fft_block[index] = session->ring[at];
    }
    session->analyzed = session->written;

    bins = max_bins < session->bin_count ? max_bins : session->bin_count;
    return yieyu_spectrum_pcm16(session->fft_block, need, 1, need, out_bins, bins);
}
