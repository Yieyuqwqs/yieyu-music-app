#ifndef YIEYU_EQ31_ABI_H
#define YIEYU_EQ31_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 31 段均衡器的 C ABI（纯 C 接口，JNI 只是它的一层薄壳）。
 *
 * 为什么单独有这一层：
 * - `eq31.h` 是纯 C++ 内核（平面 float、就地处理），测试与复用都不该被 JNI 绑死；
 * - 这一层负责"交错 PCM16 ↔ 平面 float"的搬运，**全部在 C++ 里完成**，
 *   Kotlin 侧不产生任何样本拷贝；
 * - 缓冲区在建会话时一次性分配，process 里零分配、零锁。
 */

typedef struct yieyu_eq31 yieyu_eq31;

/** 创建；sample_rate 8k..768k，channels 1..8。失败返回 NULL。 */
yieyu_eq31 *yieyu_eq31_create(int sample_rate, int channels);
void yieyu_eq31_destroy(yieyu_eq31 *eq);

/** 增益表（dB）：count==10 走十段链路并切 bands=10；其余按 31 段处理，
 *  不足补 0dB、超出截断。非有限增益按 0dB 处理。 */
void yieyu_eq31_set_gains31(yieyu_eq31 *eq, const float *gains_db, int count);
void yieyu_eq31_set_gains10(yieyu_eq31 *eq, const float *gains_db, int count);

/** 内置曲线组数（9：平坦/低音/人声/高音/摇滚/流行/古典/电子/柔和） */
int yieyu_eq31_preset_count(void);

/**
 * 取第 preset 组的 31 段增益（dB）。
 *
 * @param out_db    调用方提供的缓冲
 * @param capacity  缓冲容量（段数）
 * @return 写入的段数；preset 非法或容量不足返回 0（调用方不得当作"全 0dB"）
 * @note 返回的是只读静态表，本函数只做拷贝，不分配、不持锁。
 */
int yieyu_eq31_preset_gains(int preset, float *out_db, int capacity);

/** 段数：10 / 31 / 0（关） */
void yieyu_eq31_set_bands(yieyu_eq31 *eq, int bands);
void yieyu_eq31_set_enabled(yieyu_eq31 *eq, int enabled);
void yieyu_eq31_set_headroom(yieyu_eq31 *eq, int enabled);
void yieyu_eq31_reset(yieyu_eq31 *eq);

/**
 * 处理一块交错 PCM16。
 *
 * @param sample_count 样本总数（= 帧数 × 声道数）
 * @return 实际处理的帧数
 * @note in 与 out 可以是同一块（就地）；关闭状态只做一次 memcpy。
 */
int yieyu_eq31_process_i16(yieyu_eq31 *eq, const int16_t *in, int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_EQ31_ABI_H */
