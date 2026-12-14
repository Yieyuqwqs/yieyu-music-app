#ifndef YIEYU_AIR_ABI_H
#define YIEYU_AIR_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/** 空气感激励器的 C ABI（内核见 air.h，纯 C++17）。约定同其它模块：
 * 内核不碰 JNI，这一层只做参数转发与交错 PCM16 进出。 */
typedef struct yieyu_air yieyu_air;

/** 采样率 8k..768k，声道 1..8；失败返回 NULL。默认关闭 + 强度 0.5。 */
yieyu_air *yieyu_air_create(int sample_rate, int channels);
void yieyu_air_destroy(yieyu_air *a);

/** 整组下发开关+强度 0..1；强度非有限整组拒绝保旧值，返回 0。 */
int yieyu_air_set_params(yieyu_air *a, int enabled, float amount);
int yieyu_air_enabled(const yieyu_air *a);

/** 清空滤波/包络状态（seek/切歌；任意线程，只置标志） */
void yieyu_air_reset(yieyu_air *a);

/** 处理一块交错 PCM16，就地与异地均可。关闭/淡出完成逐字节直通。
 * @return 处理帧数；参数非法返回 0。单音频线程调用，零分配零锁。 */
int yieyu_air_process_i16(yieyu_air *a, const int16_t *in, int16_t *out,
                          int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_AIR_ABI_H */
