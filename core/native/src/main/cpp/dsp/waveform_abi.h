#ifndef YIEYU_WAVEFORM_ABI_H
#define YIEYU_WAVEFORM_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 波形峰值 + 首尾静音检测的 C ABI（纯 C 接口，JNI 只是它的一层薄壳，
 * 与 eq31_abi 同约定）。内核在 waveform.h，这里只做句柄与参数搬运。
 *
 * 共同约定：
 * - feed 带绝对起始帧位置，支持流式渐进填充与 seek 后乱序/重复填充
 *   （同区域取 max、覆盖率不重复计数）；越界部分自动裁掉。
 * - feed 在音频线程调用：零分配、零锁。snapshot 可在 UI 线程并发调用。
 * - 未测过的区域永远报"未知"，不拿 0 冒充静音。
 */

/* ---------------- 波形 ---------------- */

typedef struct yieyu_waveform yieyu_waveform;

/**
 * 创建。total_frames 是整曲帧数（时长×采样率的估计即可，见下）；
 * bucket_count 建议 240；channels 1..8。失败返回 NULL。
 *
 * total_frames 只是"hint"：它决定桶的切分。估计偏大时尾部桶永远未知、
 * 偏小时尾部帧被裁掉——所以要用 Media3 的 duration 估计，拿到更准的
 * 时长后应重建（已喂数据不迁移）。误差 1% 只让桶边界漂移 1%，可接受。
 */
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

/**
 * 喂一块交错 PCM16。start_frame 是第一帧的绝对帧位置。
 * @return 实际接受的帧数（裁掉越界后）；参数非法返回 0
 */
int64_t yieyu_waveform_feed_i16(yieyu_waveform *wave, const int16_t *in,
                                int64_t start_frame, int64_t frame_count);

/**
 * 写出每桶峰值与覆盖率。
 * @param out_peaks            容量 >= bucket_count；每桶 0..1，
 *                             未测过任何一格的桶为 -1（未知，UI 应画占位而非平线）
 * @param out_bucket_coverage  可为 NULL；每桶 0..1（分辨率 1/16 桶）
 * @param capacity             两个数组的容量（桶数）
 * @return 全局覆盖率 0..1；参数非法/容量不足返回 -1 且不写数组
 */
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

/**
 * 创建。threshold_dbfs 是静音阈值（格峰值 <= 它算静音，建议 -50）；
 * min_silence_ms：首/尾静音短于它不建议裁剪（建议 700）；
 * confirm_ms：内容须持续响过它才算开始/结束，挡孤立爆点（建议 50）；
 * window_ms：检测窗（建议 10，边界误差 < 一个窗）。失败返回 NULL。
 * 只给检测结果，跳过/裁剪逻辑由播放器接。
 */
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
