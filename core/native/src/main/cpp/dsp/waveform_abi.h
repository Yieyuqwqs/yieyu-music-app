#ifndef YIEYU_WAVEFORM_ABI_H
#define YIEYU_WAVEFORM_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/** 波形峰值 + 首尾静音检测的 C ABI（纯 C 接口，JNI 只是它的一层薄壳，
 * 与 eq31_abi 同约定）。 */

/* ---------------- 波形 ---------------- */

typedef struct yieyu_waveform yieyu_waveform;

/** 创建。total_frames 是整曲帧数（时长×采样率的估计即可，见下）；bucket_count 建议 240；
 * channels 1..8。 */
yieyu_waveform *yieyu_waveform_create(int64_t total_frames, int bucket_count,
                                      int channels);

/** 同上，用 duration_ms + sample_rate 换算 total_frames。 */
yieyu_waveform *yieyu_waveform_create_ms(int64_t duration_ms, int sample_rate,
                                         int bucket_count, int channels);

void yieyu_waveform_destroy(yieyu_waveform *wave);
void yieyu_waveform_reset(yieyu_waveform *wave);
int yieyu_waveform_bucket_count(const yieyu_waveform *wave);
int64_t yieyu_waveform_total_frames(const yieyu_waveform *wave);
/** 创建时的声道数（JNI 校验 feed 声道一致用）；NULL 返回 0 */
int yieyu_waveform_channels(const yieyu_waveform *wave);

/** 喂一块交错 PCM16。start_frame 是第一帧的绝对帧位置。@return 实际接受的帧数（裁掉越界后）；
 * 参数非法返回 0； */
int64_t yieyu_waveform_feed_i16(yieyu_waveform *wave, const int16_t *in,
                                int64_t start_frame, int64_t frame_count);

/** 写出每桶峰值与覆盖率。 */
float yieyu_waveform_snapshot(const yieyu_waveform *wave, float *out_peaks,
                              float *out_bucket_coverage, int capacity);

/* ---------------- 首尾静音 ---------------- */

typedef struct yieyu_silence yieyu_silence;

typedef struct yieyu_silence_result {
    /** 首部静音结束帧；0 = 无需裁剪，-1 = 未知（开头还没测到） */
    int64_t head_silence_end_frame;
    /** 尾部静音开始帧；total_frames = 无需裁剪，-1 = 未知（结尾还没测到） */
    int64_t tail_silence_start_frame;
    /** 全局已测覆盖率 0..1 */
    float coverage;
} yieyu_silence_result;

/** 创建。 */
yieyu_silence *yieyu_silence_create(int64_t total_frames, int sample_rate,
                                    int channels, float threshold_dbfs,
                                    int min_silence_ms, int confirm_ms,
                                    int window_ms);

void yieyu_silence_destroy(yieyu_silence *silence);
void yieyu_silence_reset(yieyu_silence *silence);
int64_t yieyu_silence_total_frames(const yieyu_silence *silence);
/** 创建时的声道数（JNI 校验 feed 声道一致用）；NULL 返回 0 */
int yieyu_silence_channels(const yieyu_silence *silence);

/** 阈值/门限可后改，格峰值都留着，改完重新 snapshot 即可，不用重喂。 */
void yieyu_silence_set_threshold_dbfs(yieyu_silence *silence, float threshold_dbfs);
void yieyu_silence_set_min_silence_ms(yieyu_silence *silence, int min_silence_ms);

/** 同 yieyu_waveform_feed_i16。 */
int64_t yieyu_silence_feed_i16(yieyu_silence *silence, const int16_t *in,
                               int64_t start_frame, int64_t frame_count);

/** @return 1 = 已写入 out；0 = 参数非法 */
int yieyu_silence_snapshot(const yieyu_silence *silence,
                           yieyu_silence_result *out);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_WAVEFORM_ABI_H */
