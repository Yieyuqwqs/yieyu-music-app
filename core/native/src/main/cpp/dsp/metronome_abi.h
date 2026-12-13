#ifndef YIEYU_METRONOME_ABI_H
#define YIEYU_METRONOME_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 节拍器的 C ABI（内核见 metronome.h）：样本级排程的咔哒声合成。
 */
typedef struct yieyu_metronome yieyu_metronome;

/** 采样率 8k..192k，声道 1..2；失败返回 NULL。默认 120BPM 4/4。 */
yieyu_metronome *yieyu_metronome_create(int sample_rate, int channels);
void yieyu_metronome_destroy(yieyu_metronome *m);

/** 创建时的声道数（JNI 容量校验用）；NULL 返回 0 */
int yieyu_metronome_channels(const yieyu_metronome *m);

/** BPM 30..300（播放中改速不跳拍）；非有限拒绝。@return 1 接受 */
int yieyu_metronome_set_bpm(yieyu_metronome *m, float bpm);
/** 每小节拍数 1..12 + 重音掩码（第 i 位=第 i 拍重音） */
int yieyu_metronome_set_beats(yieyu_metronome *m, int beats_per_bar,
                              int accent_mask);
int yieyu_metronome_set_volume(yieyu_metronome *m, float volume);

/** 从第一拍重音开始 / 停止（render 输出静音） */
void yieyu_metronome_start(yieyu_metronome *m);
void yieyu_metronome_stop(yieyu_metronome *m);

/** 渲染一块交错 PCM16。@return 帧数；单渲染线程，零分配 */
int yieyu_metronome_render_i16(yieyu_metronome *m, int16_t *out, int frames);

/** out[3] = {小节内拍序（-1 未运行）, 本拍比例 0..1, 累计拍数} */
void yieyu_metronome_beat_state(yieyu_metronome *m, float *out, int count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_METRONOME_ABI_H */
