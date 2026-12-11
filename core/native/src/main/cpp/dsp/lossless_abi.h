#ifndef YIEYU_LOSSLESS_ABI_H
#define YIEYU_LOSSLESS_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 假无损检测的 C ABI（内核见 lossless.h，四层证据算法）。
 * 约定同其它模块：内核纯 C++，这一层只做参数转发。
 *
 * 线程契约：
 *  - feed_i16 在音频线程调用，只累积（预分配、零锁），喂处理前的原始输入；
 *  - report 在非音频线程调用，只读带谱快照做判决；
 *  - reset 任意线程可调，下一块 feed 开头生效（切歌时调）；
 *  - destroy 前须保证没有并发 feed/report（Kotlin 侧 NativeHandleGuard 保证）。
 */
typedef struct yieyu_lossless yieyu_lossless;

typedef enum yieyu_lossless_verdict {
    YIEYU_LOSSLESS_UNKNOWN = 0,        /* 样本不足/太安静/采样率太低，判不了 */
    YIEYU_LOSSLESS_LIKELY = 1,         /* 大概率真无损 */
    YIEYU_LOSSLESS_SUSPECT_320K = 2,   /* 疑似 320k 转码 */
    YIEYU_LOSSLESS_SUSPECT_MID_LOW = 3,/* 疑似中低码率转码 */
    YIEYU_LOSSLESS_NATURAL_DECAY = 4,  /* 高频自然衰减，判不了 */
} yieyu_lossless_verdict;

typedef struct yieyu_lossless_report {
    float cutoff_hz;        /* 边缘估计 Hz；未知时为 0（不给不可靠数字） */
    float drop_db;          /* 平台到顶端三带中位数的跌落 dB；未知时为 0 */
    int confidence;         /* 0..100，对结论的确定度 */
    int verdict;            /* yieyu_lossless_verdict */
    float analyzed_seconds; /* 已累积时长，样本不足时 UI 据此显示进度 */
} yieyu_lossless_report;

/** 采样率 8000..384000；非法或分配失败返回 NULL。采样率 <42000 能建但永远判未知 */
yieyu_lossless *yieyu_lossless_create(int sample_rate);
void yieyu_lossless_destroy(yieyu_lossless *h);
void yieyu_lossless_reset(yieyu_lossless *h);

/** 创建时的采样率；NULL 返回 0 */
int yieyu_lossless_sample_rate(yieyu_lossless *h);

/**
 * 音频线程喂交错 PCM16，channels 1（单声道）或 2（立体声，逐声道分析取最大）。
 * @return 消费的帧数；参数非法返回 0。
 */
int yieyu_lossless_feed_i16(yieyu_lossless *h, const int16_t *pcm, int frames, int channels);

/** 非音频线程取判决。@return verdict（同 out->verdict）；h/out 为 NULL 返回 UNKNOWN */
int yieyu_lossless_get_report(yieyu_lossless *h, yieyu_lossless_report *out);

#ifdef __cplusplus
}
#endif

#endif
