#ifndef YIEYU_MULTIBAND_ABI_H
#define YIEYU_MULTIBAND_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 四段压缩 + 激励器的 C ABI（内核见 multiband.h，纯 C++17）。
 * 约定同其它模块：内核不碰 JNI，这一层只做参数转发与交错 PCM16 进出。
 * 段序恒为：0 低频(<200Hz) 1 中低(200-1k) 2 中高(1k-4k) 3 高频(>4k)。
 */
typedef struct yieyu_multiband yieyu_multiband;

/** 预设：0 平坦 1 低音增强 2 人声清晰 3 高频空气感（自定义 = 显式参数） */
enum {
    YIEYU_MULTIBAND_PRESET_FLAT = 0,
    YIEYU_MULTIBAND_PRESET_BASS = 1,
    YIEYU_MULTIBAND_PRESET_VOCAL = 2,
    YIEYU_MULTIBAND_PRESET_AIR = 3,
    YIEYU_MULTIBAND_PRESET_COUNT = 4,
    YIEYU_MULTIBAND_BANDS = 4
};

/** 采样率 8k..768k，声道 1..8；失败返回 NULL。默认关闭 + 平坦参数。 */
yieyu_multiband *yieyu_multiband_create(int sample_rate, int channels);
void yieyu_multiband_destroy(yieyu_multiband *m);

void yieyu_multiband_set_enabled(yieyu_multiband *m, int enabled);
int yieyu_multiband_enabled(const yieyu_multiband *m);

/**
 * 整组参数下发：gain_db/threshold_db/ratio 各 4 个（段序见上），
 * exciter 0..1。任一非有限整组拒绝保持旧值；有限值钳制
 * （增益 ±12dB、阈值 -48..0dB、压缩比 1..20）。
 * @return 1 接受，0 拒绝
 */
int yieyu_multiband_set_params(yieyu_multiband *m, const float *gain_db,
                               const float *threshold_db, const float *ratio,
                               float exciter);

/**
 * 读预设表（唯一数据源在内核，UI 选预设时读回填推子）。
 * 四个输出数组各至少 4 个 float，exciter_out 可为 NULL。
 * @return 1 成功，0 预设编号非法/指针为空
 */
int yieyu_multiband_preset_params(int preset, float *gain_db,
                                  float *threshold_db, float *ratio,
                                  float *exciter_out);

/** 清空滤波/包络状态（seek/切歌；任意线程，只置标志） */
void yieyu_multiband_reset(yieyu_multiband *m);

/** 实际分频点 Hz（index 0/1/2 = 200/1k/4k，低采样率被钳）；非法返回 0 */
float yieyu_multiband_crossover_hz(const yieyu_multiband *m, int index);

/**
 * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
 * 关闭时逐字节直通。@return 处理帧数；参数非法返回 0。
 * 单音频线程调用，零分配零锁。
 */
int yieyu_multiband_process_i16(yieyu_multiband *m, const int16_t *in,
                                int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_MULTIBAND_ABI_H */
