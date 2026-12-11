#ifndef YIEYU_VOCAL_ABI_H
#define YIEYU_VOCAL_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 人声消除 / 伴奏 + 人声增强的 C ABI（内核见 vocal.h，纯 C++17）。
 *
 * 约定同其它模块：内核不碰 JNI，这一层只做参数转发与交错 PCM16 进出。
 * 集成提示（协调者）：把 dsp/vocal_abi.cpp 与 dsp/vocal_jni.cpp 加入
 * CMakeLists 的 yieyu_native 源列表即可，无其它依赖（FFT 复用 convolver.h）。
 */
typedef struct yieyu_vocal yieyu_vocal;

/** 模式：0 原唱直通 / 1 伴奏（压中置人声）/ 2 人声增强（抬中置） */
enum {
    YIEYU_VOCAL_MODE_ORIGINAL = 0,
    YIEYU_VOCAL_MODE_ACCOMPANIMENT = 1,
    YIEYU_VOCAL_MODE_ENHANCE = 2
};

/** 采样率 8k..768k，声道 1..8；失败返回 NULL。默认模式 0、强度 1。 */
yieyu_vocal *yieyu_vocal_create(int sample_rate, int channels);
void yieyu_vocal_destroy(yieyu_vocal *v);

/** 设置模式（0/1/2）；非法值拒绝并保持旧值。@return 1 接受，0 拒绝 */
int yieyu_vocal_set_mode(yieyu_vocal *v, int mode);
/** 设置强度 0..1（有限值自动夹取）；NaN/±Inf 拒绝。@return 1 接受，0 拒绝 */
int yieyu_vocal_set_strength(yieyu_vocal *v, float strength);
/** 当前模式 / 强度（NULL 时分别返回 0 / 0） */
int yieyu_vocal_mode(const yieyu_vocal *v);
float yieyu_vocal_strength(const yieyu_vocal *v);

/** 清空 STFT/延迟线状态（seek/切歌时调；任意线程，只置标志） */
void yieyu_vocal_reset(yieyu_vocal *v);

/**
 * 固定延迟帧数：声道 ≥2 时为 FFT 长度（44.1/48k 为 2048 帧，约 46ms），
 * 与模式/强度/块大小无关，原唱直通也走同一延迟线（逐字节干声）；
 * 单声道直通为 0。NULL 返回 -1。
 */
int yieyu_vocal_latency_frames(const yieyu_vocal *v);

/**
 * 是否具备分离条件：声道 ≥2 返回 1；单声道返回 0——此时 process 如实
 * 逐字节直通（无左右差可分），UI 应据此标注「单声道无法分离」而非假装生效。
 * NULL 返回 0。
 */
int yieyu_vocal_can_separate(const yieyu_vocal *v);

/** 创建时的声道数 / 采样率（NULL 返回 0） */
int yieyu_vocal_channels(const yieyu_vocal *v);
int yieyu_vocal_sample_rate(const yieyu_vocal *v);

/**
 * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
 * @param sample_count 样本总数（= 帧数 × 声道数；非整帧尾巴原样透传）
 * @return 处理的帧数；参数非法返回 0。单音频线程调用，零分配零锁。
 */
int yieyu_vocal_process_i16(yieyu_vocal *v, const int16_t *in, int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_VOCAL_ABI_H */
