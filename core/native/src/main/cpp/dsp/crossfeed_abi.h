#ifndef YIEYU_CROSSFEED_ABI_H
#define YIEYU_CROSSFEED_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Crossfeed（BS2B 式耳机串音）的 C ABI（内核见 crossfeed.h）。
 * 约定同其它模块：内核不碰 JNI，这一层只做参数转发与交错 PCM16 进出。
 */
typedef struct yieyu_crossfeed yieyu_crossfeed;

/** 采样率 8k..768k，声道 1..8；失败返回 NULL。默认强度 0（关）。 */
yieyu_crossfeed *yieyu_crossfeed_create(int sample_rate, int channels);
void yieyu_crossfeed_destroy(yieyu_crossfeed *cf);

/** 设置强度 0..1（有限值自动夹取）；NaN/±Inf 拒绝。@return 1 接受，0 拒绝 */
int yieyu_crossfeed_set_strength(yieyu_crossfeed *cf, float strength);
float yieyu_crossfeed_strength(const yieyu_crossfeed *cf);

/** 清空延迟线/低通状态（seek/切歌时调；任意线程，只置标志） */
void yieyu_crossfeed_reset(yieyu_crossfeed *cf);

/** 串音延迟样本数（约 0.27ms）；NULL 返回 -1 */
int yieyu_crossfeed_delay_samples(const yieyu_crossfeed *cf);

/**
 * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
 * @param sample_count 样本总数（= 帧数 × 声道数；非整帧尾巴原样透传）
 * @return 处理的帧数；参数非法返回 0。强度 0/单声道逐字节直通，
 * 中置内容恒等。单音频线程调用，零分配零锁。
 */
int yieyu_crossfeed_process_i16(yieyu_crossfeed *cf, const int16_t *in,
                                int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_CROSSFEED_ABI_H */
