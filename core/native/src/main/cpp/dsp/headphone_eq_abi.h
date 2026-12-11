#ifndef YIEYU_HEADPHONE_EQ_ABI_H
#define YIEYU_HEADPHONE_EQ_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 耳机校正 EQ 的 C ABI（内核见 headphone_eq.h，曲线表见
 * headphone_profiles.h，数据来源 AutoEq / MIT，见 NOTICE-autoeq.txt）。
 * 约定同其它模块：内核不碰 JNI，这一层只做参数转发与交错 PCM16 进出。
 */
typedef struct yieyu_headphone_eq yieyu_headphone_eq;

/** 内置型号数（曲线表长度；UI 据此校验目录是否与 native 一致） */
int yieyu_headphone_eq_profile_count(void);
/** 第 profile 款型号名 / 测量者；非法返回 NULL。返回静态字符串，不分配。 */
const char *yieyu_headphone_eq_profile_name(int profile);
const char *yieyu_headphone_eq_profile_source(int profile);

/** 采样率 8k..768k，声道 1..8；失败返回 NULL。默认关闭、型号 0、强度 1。 */
yieyu_headphone_eq *yieyu_headphone_eq_create(int sample_rate, int channels);
void yieyu_headphone_eq_destroy(yieyu_headphone_eq *eq);

void yieyu_headphone_eq_set_enabled(yieyu_headphone_eq *eq, int enabled);
/** 设置型号 id；非法值拒绝并保持旧值。@return 1 接受，0 拒绝 */
int yieyu_headphone_eq_set_profile(yieyu_headphone_eq *eq, int profile);
/** 设置强度 0..1（有限值自动夹取）；NaN/±Inf 拒绝。@return 1 接受，0 拒绝 */
int yieyu_headphone_eq_set_strength(yieyu_headphone_eq *eq, float strength);
int yieyu_headphone_eq_enabled(const yieyu_headphone_eq *eq);
int yieyu_headphone_eq_profile(const yieyu_headphone_eq *eq);
float yieyu_headphone_eq_strength(const yieyu_headphone_eq *eq);

/** 清空滤波状态（seek/切歌时调；任意线程，只置标志） */
void yieyu_headphone_eq_reset(yieyu_headphone_eq *eq);

/**
 * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
 * @param sample_count 样本总数（= 帧数 × 声道数；非整帧尾巴原样透传）
 * @return 处理的帧数；参数非法返回 0。关闭/强度 0 且过渡完成时逐字节直通。
 * 单音频线程调用，零分配零锁，零延迟。
 */
int yieyu_headphone_eq_process_i16(yieyu_headphone_eq *eq, const int16_t *in,
                                   int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_HEADPHONE_EQ_ABI_H */
