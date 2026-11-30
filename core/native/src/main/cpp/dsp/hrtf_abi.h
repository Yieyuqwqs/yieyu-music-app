#ifndef YIEYU_HRTF_ABI_H
#define YIEYU_HRTF_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 头追空间音频的 C ABI（内核见 hrtf.h）。
 * 与 eq31 / vinyl / surround / conv 同一套约定：
 * 内核纯 C++，这一层只做参数转发与交错 PCM16 进出，不碰 JNI。
 */
typedef struct yieyu_hrtf yieyu_hrtf;

/** 仅立体声、采样率 8k..192k；没有 Steam Audio SDK 时返回 NULL（不伪造效果） */
yieyu_hrtf *yieyu_hrtf_create(int sample_rate, int channels);
void yieyu_hrtf_destroy(yieyu_hrtf *h);

/** 开/关：关 = 逐字节直通（零延迟） */
void yieyu_hrtf_set_enabled(yieyu_hrtf *h, int on);

/** 头部朝向：right(3)+up(3)+ahead(3)；非法值忽略 */
void yieyu_hrtf_set_listener(yieyu_hrtf *h, const float *values);

/** @return 处理帧数 */
int yieyu_hrtf_process_i16(yieyu_hrtf *h, const int16_t *in, int16_t *out, int sample_count);

/** 是否真的可用（1 = 链上了 SDK 并初始化成功） */
int yieyu_hrtf_ready(yieyu_hrtf *h);

/** 诊断：[0]=是否可用 [1]=累计块数 [2]=最近一块左右差 [3]=被清零的样本数 */
void yieyu_hrtf_debug(yieyu_hrtf *h, int *out, int count);

#ifdef __cplusplus
}
#endif

#endif
