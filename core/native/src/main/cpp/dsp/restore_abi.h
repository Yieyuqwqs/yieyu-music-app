#ifndef YIEYU_RESTORE_ABI_H
#define YIEYU_RESTORE_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 修复内核（去削波 + 降噪）的 C ABI（内核见 restore.h，纯 C++17）。
 *
 * 约定同其它模块：内核不碰 JNI，这一层只做参数转发与交错 PCM16 进出。
 * 集成提示（协调者）：把 dsp/restore_abi.cpp 与 dsp/restore_jni.cpp 加入
 * CMakeLists 的 yieyu_native 源列表即可，无其它依赖（FFT 复用 convolver.h）。
 */
typedef struct yieyu_restore yieyu_restore;

/** 采样率 8k..768k，声道 1..8；失败返回 NULL。默认两项都关。 */
yieyu_restore *yieyu_restore_create(int sample_rate, int channels);
void yieyu_restore_destroy(yieyu_restore *r);

/**
 * 整组设置：去削波开关+强度、降噪开关+强度（强度 0..1，有限值夹取）。
 * 任一强度非有限整组拒绝、保持旧值。@return 1 接受，0 拒绝
 */
int yieyu_restore_set_params(yieyu_restore *r, int declip_enabled,
                             float declip_strength, int denoise_enabled,
                             float denoise_strength);

/** 当前参数（NULL 时开关返回 0、强度返回 0） */
int yieyu_restore_declip_enabled(const yieyu_restore *r);
float yieyu_restore_declip_strength(const yieyu_restore *r);
int yieyu_restore_denoise_enabled(const yieyu_restore *r);
float yieyu_restore_denoise_strength(const yieyu_restore *r);
/** 任一修复真在工作（开关开且强度 >0）；NULL 返回 0 */
int yieyu_restore_active(const yieyu_restore *r);

/** 清空 STFT/噪声估计/延迟线状态（seek/切歌时调；任意线程，只置标志） */
void yieyu_restore_reset(yieyu_restore *r);

/**
 * 固定延迟帧数：恒为 FFT 长度（44.1/48k 为 2048 帧，约 46ms），
 * 与开关/强度/块大小无关，两项都关也走同一延迟线（逐字节干声）。
 * NULL 返回 -1。
 */
int yieyu_restore_latency_frames(const yieyu_restore *r);

/** 创建时的声道数 / 采样率（NULL 返回 0） */
int yieyu_restore_channels(const yieyu_restore *r);
int yieyu_restore_sample_rate(const yieyu_restore *r);

/**
 * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
 * @param sample_count 样本总数（= 帧数 × 声道数；非整帧尾巴原样透传）
 * @return 处理的帧数；参数非法返回 0。单音频线程调用，零分配零锁。
 * 声道 >2 时只修前两声道，其余走同一延迟线保持对齐。
 */
int yieyu_restore_process_i16(yieyu_restore *r, const int16_t *in,
                              int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_RESTORE_ABI_H */
