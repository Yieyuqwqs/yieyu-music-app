#ifndef YIEYU_AUDIO_ENGINE_H
#define YIEYU_AUDIO_ENGINE_H

#include <stdint.h>

/* 纯 C ABI：C 和 C++ 都能直接调用，也方便以后换实现 */
#ifdef __cplusplus
extern "C" {
#endif

/**
 * 计算频谱。
 * @param pcm         交错 PCM16 样本
 * @param sample_count 样本总数（= 帧数 * 声道数）
 * @param channels     声道数（1 或 2）
 * @param fft_size     FFT 点数（建议 1024，不足补零）
 * @param out_bins     输出，归一化到 0..1 的频谱能量
 * @param bin_count    out_bins 长度
 * @return 实际写入的 bin 数
 */
int yieyu_spectrum_pcm16(const int16_t *pcm, int sample_count, int channels,
                         int fft_size, float *out_bins, int bin_count);

/** 就地乘增益并做硬限幅（gain = 1.0 表示不改）。适合「确定不削顶」的场合与单测。 */
void yieyu_apply_gain(int16_t *pcm, int sample_count, float gain);

/**
 * 就地乘增益 + **软限幅**：0.8 满量程内保持线性，超过后按 tanh 曲线压缩。
 * 播放链路用这个（gain > 1 时不至于把波形削成方波）。
 */
void yieyu_apply_gain_soft(int16_t *pcm, int sample_count, float gain);

/** 峰值电平 0..1，用来做 VU / 呼吸灯 */
float yieyu_peak_level(const int16_t *pcm, int sample_count, int channels);

/** 引擎自检信息 */
const char *yieyu_engine_version(void);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_AUDIO_ENGINE_H */
