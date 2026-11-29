#ifndef YIEYU_VINYL_ABI_H
#define YIEYU_VINYL_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 模拟黑胶 / 胆机的 C ABI（内核见 vinyl.h，纯 C++17）。
 *
 * 和 eq31 一样的分层：内核不碰 JNI，这一层只负责
 * 「交错 PCM16 ↔ 平面 float」的搬运与参数转发。
 */
typedef struct yieyu_vinyl yieyu_vinyl;

/** 采样率 8k..768k，声道 1..8；失败返回 NULL */
yieyu_vinyl *yieyu_vinyl_create(int sample_rate, int channels);
void yieyu_vinyl_destroy(yieyu_vinyl *v);

/** 味精总量 0..1（0 = 干声，1 = 最重） */
void yieyu_vinyl_set_amount(yieyu_vinyl *v, float amount);
void yieyu_vinyl_set_tube(yieyu_vinyl *v, int on);     /**< 胆机软削波 */
void yieyu_vinyl_set_noise(yieyu_vinyl *v, int on);    /**< 底噪（嘶声 + 颗粒） */
void yieyu_vinyl_set_wow(yieyu_vinyl *v, int on);      /**< 内摇（抖晃） */
void yieyu_vinyl_set_quality(yieyu_vinyl *v, int hi);  /**< 4x 过采样 */
void yieyu_vinyl_set_lpf(yieyu_vinyl *v, int on);      /**< 16kHz 低通（蓝牙防毛刺） */
void yieyu_vinyl_set_enabled(yieyu_vinyl *v, int on);  /**< 关 = 逐字节直通 */
void yieyu_vinyl_reset(yieyu_vinyl *v);

/**
 * 处理一块交错 PCM16。
 * @param sample_count 样本总数（= 帧数 × 声道数）
 * @return 处理的帧数；关闭状态只做一次 memcpy
 */
int yieyu_vinyl_process_i16(yieyu_vinyl *v, const int16_t *in, int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_VINYL_ABI_H */
