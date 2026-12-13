#ifndef YIEYU_HIRES_ABI_H
#define YIEYU_HIRES_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 升频（Hi-Res）的 C ABI（内核见 hires.h）。
 * 约定同其它模块：内核纯 C++，这一层只做参数转发与交错 PCM16 进出。
 */
typedef struct yieyu_hires yieyu_hires;

/** 输入/输出采样率 8k..384k；声道 1..2；输出==输入时返回 NULL（没有意义） */
yieyu_hires *yieyu_hires_create(int in_rate, int channels, int out_rate);
void yieyu_hires_destroy(yieyu_hires *h);
/** 清空历史环（seek/切歌；任意线程，只置标志，下一块 process 生效） */
void yieyu_hires_reset(yieyu_hires *h);

/** 创建时的声道数（JNI 校验 DirectByteBuffer 容量用）；NULL 返回 0 */
int yieyu_hires_channels(yieyu_hires *h);

/** 给定输入帧数最多产生多少输出帧（调用方据此分配输出缓冲） */
int yieyu_hires_max_frames(yieyu_hires *h, int in_frames);

/** @return 实际写出的帧数 */
int yieyu_hires_process_i16(yieyu_hires *h, const int16_t *in, int in_frames, int16_t *out, int out_capacity_frames);

/** 诊断：[0]=就绪 [1]=相位数 [2]=输入率 [3]=输出率 */
void yieyu_hires_debug(yieyu_hires *h, int *out, int count);

#ifdef __cplusplus
}
#endif

#endif
