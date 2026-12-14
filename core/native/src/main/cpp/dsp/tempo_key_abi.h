#ifndef YIEYU_TEMPO_KEY_ABI_H
#define YIEYU_TEMPO_KEY_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/** BPM + 调性检测的 C ABI（内核见 tempo_key.h）。约定同其它模块：内核纯 C++，
 * 这一层只做参数转发。 */
typedef struct yieyu_tempo_key yieyu_tempo_key;

typedef struct yieyu_tempo_key_snapshot {
    float bpm;               /* 0 = 未知 */
    float bpm_confidence;    /* 0..1 */
    int key_pc;              /* 0=C .. 11=B；-1 = 未知 */
    int key_minor;           /* 0 大调 / 1 小调 */
    float key_confidence;    /* 0..1 */
    float energy;            /* 0..1，情绪歌单打底 */
    float analyzed_seconds;  /* 已累积分析时长 */
    float pulse_strength;    /* 最近 onset 强度 0..1 */
    float pulse_age_seconds; /* 距最近 onset 秒数；-1 = 从未触发 */
    int64_t onset_count;
} yieyu_tempo_key_snapshot;

/** 采样率 8000..384000、声道 1..8；非法或分配失败返回 NULL。 */
yieyu_tempo_key *yieyu_tempo_key_create(int sample_rate, int channels);
void yieyu_tempo_key_destroy(yieyu_tempo_key *h);
void yieyu_tempo_key_reset(yieyu_tempo_key *h);

/** 缓存命中时关累积（只留 onset 脉冲，不重复算 BPM/调性）。 */
void yieyu_tempo_key_set_accumulation(yieyu_tempo_key *h, int enabled);

/** 音频线程喂交错 PCM16，channels 须与 create 时一致。@return 消费帧数。 */
int yieyu_tempo_key_feed_i16(yieyu_tempo_key *h, const int16_t *pcm, int frames,
                             int channels);

/** 非音频线程取快照。@return 1 成功；h/out 为 NULL 返回 0。 */
int yieyu_tempo_key_get_snapshot(yieyu_tempo_key *h,
                                 yieyu_tempo_key_snapshot *out);

/** 脉冲专用（20fps 可视化）：只填 pulse_strength/pulse_age_seconds/onset_count。 */
int yieyu_tempo_key_get_pulse(yieyu_tempo_key *h,
                              yieyu_tempo_key_snapshot *out);

/** 短时色度（和弦估计）：out_chroma 至少 12 个 float（0=C..11=B，非负未归一），
 * out_energy 为总能量。 */
int yieyu_tempo_key_get_chroma(yieyu_tempo_key *h, float *out_chroma,
                               float *out_energy);

#ifdef __cplusplus
}
#endif

#endif
