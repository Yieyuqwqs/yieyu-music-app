#ifndef YIEYU_LOSSLESS_PROBE_ABI_H
#define YIEYU_LOSSLESS_PROBE_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 假无损鉴别器的 C ABI（纯 C，JNI 只是薄壳）。
 *
 * 线程约定（很重要）：
 * - yieyu_lossless_feed 允许在音频线程调用：只做下混 + 写环形缓冲，不做 FFT；
 * - drain / report / reset 只在分析线程（或测试线程）调用。
 */
typedef struct yieyu_lossless yieyu_lossless;

/** 创建；sample_rate 8k..768k，channels 1..8，fft_size 会被收成 2 的幂（1024..16384） */
yieyu_lossless *yieyu_lossless_create(int sample_rate, int channels, int fft_size);
void yieyu_lossless_destroy(yieyu_lossless *probe);

/** 清空统计（切歌时调） */
void yieyu_lossless_reset(yieyu_lossless *probe);

/** 音频线程：喂交错 PCM16，只做下混与入队 */
void yieyu_lossless_feed(yieyu_lossless *probe, const int16_t *pcm, int sample_count, int channels);

/** 分析线程：吃掉最多 max_frames 帧 FFT，返回实际处理帧数 */
int yieyu_lossless_drain(yieyu_lossless *probe, int max_frames);

/**
 * report 输出数组的槽位（长度 8）。
 *
 * **整个仓库只允许在这里定义一次**（CI #454 的根因）。
 * 事故：audio_engine.h 里另有一份 `#define YIEYU_LOSSLESS_SLOTS 6`，
 * 两个 TU 各看到不同的值，于是 JNI 侧按 6 开栈数组、fill_slots 按 8 写，
 * 越界写坏栈 → 仪器测试进程直接崩，Kotlin 又因为返回值 6 ≠ 8 一直在等。
 * 规则 39 会拦"同名宏被定义两次"。
 */
#define YIEYU_LOSSLESS_SLOTS 8

/**
 * 取报告。out 按下面顺序写入：
 *   [0] cutoff_hz  [1] drop_db   [2] confidence  [3] verdict  [4] frames  [5] seconds
 *   [6] score(0~100)  [7] hard_edge(0/1)
 * @return 写入的槽数；容量不足或参数非法返回 0（调用方不得当作"判定了"）
 */
int yieyu_lossless_report(const yieyu_lossless *probe, double *out, int capacity);

#ifdef __cplusplus
}
#endif

#endif
