#ifndef YIEYU_LOUDNESS_ABI_H
#define YIEYU_LOUDNESS_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * EBU R128 / BS.1770 响度测量的 C ABI（内核见 loudness.h，JNI 只是薄壳）。
 *
 * 线程契约：
 * - feed_i16：音频线程、调用须串行（单生产者）；零分配、零锁，
 *   只做 K-weighting 滤波 + 能量累积 + 真峰值插值；
 * - get_snapshot：任意非音频线程，可与 feed 并发；对数与两段门限
 *   计算都在这里做；
 * - reset：任意线程，只置标志，下一次 feed 真正清状态，
 *   期间 snapshot 报空；
 * - create/destroy：不得与上述并发（会话建/关时调用）。
 */

typedef struct yieyu_loudness yieyu_loudness;

/** snapshot 输出。无信号/未喂满时对应字段为 -inf（不是 0，调用方勿当电平用） */
typedef struct yieyu_loudness_snapshot {
    double momentary_lufs;    /**< 400ms 滑窗 */
    double short_term_lufs;   /**< 3s 滑窗 */
    double integrated_lufs;   /**< 两段门限（-70 LUFS 绝对 + -10 LU 相对）；
                                   喂满首个 400ms 块前为 -inf */
    double true_peak_dbtp;    /**< 4x 过采样真峰值 */
    double sample_peak_dbfs;  /**< 样本峰值 */
    double duration_seconds;  /**< 已喂时长 = frames / sample_rate */
    uint64_t frames;          /**< 已喂帧数 */
    uint64_t gated_blocks;    /**< 计入 integrated 的 400ms 块数 */
} yieyu_loudness_snapshot;

/** 创建；sample_rate 8k..768k，channels 1..8。失败返回 NULL。 */
yieyu_loudness *yieyu_loudness_create(int sample_rate, int channels);
void yieyu_loudness_destroy(yieyu_loudness *meter);

/** 创建时的声道数（JNI 校验 feed 声道一致用）；NULL 返回 0 */
int yieyu_loudness_channels(const yieyu_loudness *meter);

/** 请求清零（换歌/seek 时调用）；语义见上方线程契约 */
void yieyu_loudness_reset(yieyu_loudness *meter);

/**
 * 喂一块交错 PCM16（只测量，不改样本）。
 * @param frame_count 帧数（不是样本总数）
 * @return 实际消费的帧数；参数非法返回 0
 */
int yieyu_loudness_feed_i16(yieyu_loudness *meter, const int16_t *in, int frame_count);

/** 取快照写入 out。成功返回 1，参数非法返回 0（out 不动）。 */
int yieyu_loudness_get_snapshot(yieyu_loudness *meter, yieyu_loudness_snapshot *out);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_LOUDNESS_ABI_H */
