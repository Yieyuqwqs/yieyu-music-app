#ifndef YIEYU_VOCODER_ABI_H
#define YIEYU_VOCODER_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 高质量变调/变速（相位声码器）的 C ABI（内核见 vocoder.h，纯 C++17）。
 * 流式 push/pull：进出帧数不等（变速的本质），与 Sonic 契约同构。
 */
typedef struct yieyu_vocoder yieyu_vocoder;

/** 采样率 8k..768k，声道 1..8；失败返回 NULL。默认 speed=1/pitch=1 直通。 */
yieyu_vocoder *yieyu_vocoder_create(int sample_rate, int channels);
void yieyu_vocoder_destroy(yieyu_vocoder *v);

/** 创建时的声道数（JNI 校验 push/pull 声道一致用）；NULL 返回 0 */
int yieyu_vocoder_channels(const yieyu_vocoder *v);

/**
 * speed 0.5..2.0、pitch_ratio 2^(-6/12)..2^(+6/12)；有限值钳制，
 * 非有限整组拒绝保持旧值；两者都距 1 不足 0.001 时吸附直通。
 * @return 1 接受，0 拒绝
 */
int yieyu_vocoder_set_speed_pitch(yieyu_vocoder *v, float speed,
                                  float pitch_ratio);
float yieyu_vocoder_speed(const yieyu_vocoder *v);
float yieyu_vocoder_pitch_ratio(const yieyu_vocoder *v);
/** 中性参数（直通、零延迟）：处理器层据此决定 isActive。NULL 返回 1 */
int yieyu_vocoder_is_neutral(const yieyu_vocoder *v);

/** 清空延迟线/相位/OLA（seek/切歌；任意线程，只置标志） */
void yieyu_vocoder_reset(yieyu_vocoder *v);
/** 输入结束：之后 pull 排空尾巴至目标总帧数 */
void yieyu_vocoder_finish(yieyu_vocoder *v);
/** finish 且尾巴已排空。NULL 返回 1 */
int yieyu_vocoder_ended(const yieyu_vocoder *v);

/** 固定延迟（输入帧）：一个 FFT 窗（44.1/48k 为 4096）；直通为 0；NULL 返回 -1 */
int yieyu_vocoder_latency_frames(const yieyu_vocoder *v);

/**
 * 喂入交错 PCM16（frames 为帧数），返回消费帧数（环满部分消费，
 * pull 排空后再喂剩余）。finish 后返回 0。单音频线程，零分配。
 */
int yieyu_vocoder_push_i16(yieyu_vocoder *v, const int16_t *in, int frames);
/**
 * 取出交错 PCM16，最多 max_frames 帧，返回产出帧数。
 * finish 后排空至目标总帧数（时长精确），ended 后恒返回 0。
 */
int yieyu_vocoder_pull_i16(yieyu_vocoder *v, int16_t *out, int max_frames);
/** 当前可立即 pull 的帧数估计（备输出缓冲用；不推进状态） */
int yieyu_vocoder_available_frames(const yieyu_vocoder *v);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_VOCODER_ABI_H */
