#ifndef YIEYU_SURROUND_ABI_H
#define YIEYU_SURROUND_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 环绕声的 C ABI（内核见 surround.h，纯 C++17）。
 * 和 eq31 / vinyl 一样：内核不碰 JNI，这一层只做参数转发与交错 PCM16 进出。
 */
typedef struct yieyu_surround yieyu_surround;

/** 采样率 8k..192k，声道 1..8；失败返回 NULL */
yieyu_surround *yieyu_surround_create(int sample_rate, int channels);
void yieyu_surround_destroy(yieyu_surround *s);

/** 0=关 1=声场 2=沉浸 3=旋转 */
void yieyu_surround_set_mode(yieyu_surround *s, int mode);
/** 强度 0..1 */
void yieyu_surround_set_amount(yieyu_surround *s, float amount);
/** 旋转速度 0.02..0.60 Hz（其它模式忽略） */
void yieyu_surround_set_speed(yieyu_surround *s, float hz);
/** 关 = 逐字节直通 */
void yieyu_surround_set_enabled(yieyu_surround *s, int on);
void yieyu_surround_reset(yieyu_surround *s);

/** @return 处理的帧数 */
int yieyu_surround_process_i16(yieyu_surround *s, const int16_t *in, int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif
