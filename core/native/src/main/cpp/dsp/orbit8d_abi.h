#ifndef YIEYU_ORBIT8D_ABI_H
#define YIEYU_ORBIT8D_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 8D 旋转（声源绕头双耳渲染）的 C ABI（内核见 orbit8d.h）。
 * 约定同其它模块：内核不碰 JNI，这一层只做参数转发与交错 PCM16 进出。
 */
typedef struct yieyu_orbit8d yieyu_orbit8d;

/** 采样率 8k..768k，声道 1..8；失败返回 NULL。默认强度 0（关）、速度 0.08Hz。 */
yieyu_orbit8d *yieyu_orbit8d_create(int sample_rate, int channels);
void yieyu_orbit8d_destroy(yieyu_orbit8d *o);

/** 强度 0..1（0=关）；NaN/±Inf 拒绝。@return 1 接受，0 拒绝 */
int yieyu_orbit8d_set_strength(yieyu_orbit8d *o, float strength);
/** 速度 Hz，夹到 0.02..0.5；NaN/±Inf 拒绝。@return 1 接受，0 拒绝 */
int yieyu_orbit8d_set_speed(yieyu_orbit8d *o, float hz);
float yieyu_orbit8d_strength(const yieyu_orbit8d *o);
float yieyu_orbit8d_speed(const yieyu_orbit8d *o);

/** 清空延迟线/相位（seek/切歌时调；任意线程，只置标志） */
void yieyu_orbit8d_reset(yieyu_orbit8d *o);

/**
 * 处理一块交错 PCM16，in == out 就地可。
 * @return 处理帧数；参数非法 0。强度 0/单声道逐字节直通。
 * 单音频线程调用，零分配零锁。
 */
int yieyu_orbit8d_process_i16(yieyu_orbit8d *o, const int16_t *in,
                              int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_ORBIT8D_ABI_H */
