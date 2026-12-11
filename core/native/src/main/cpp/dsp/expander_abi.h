#ifndef YIEYU_EXPANDER_ABI_H
#define YIEYU_EXPANDER_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 动态范围扩展器（expander）的 C ABI（内核见 expander.h，纯 C++17）。
 * 约定同其它模块：内核不碰 JNI，这一层只做参数转发与交错 PCM16 进出。
 * 会话层顺序：EQ → 扩展器 → 多段压缩 → 混响（理由见 expander.h 文件头）。
 */
typedef struct yieyu_expander yieyu_expander;

/** 模式：0 向下扩展（压低阈值以下） 1 向上扩展（抬高阈值以上） */
enum {
    YIEYU_EXPANDER_MODE_DOWNWARD = 0,
    YIEYU_EXPANDER_MODE_UPWARD = 1
};

/** 采样率 8k..768k，声道 1..8；失败返回 NULL。默认关闭 + 向下 -24dB/2:1。 */
yieyu_expander *yieyu_expander_create(int sample_rate, int channels);
void yieyu_expander_destroy(yieyu_expander *e);

void yieyu_expander_set_enabled(yieyu_expander *e, int enabled);
int yieyu_expander_enabled(const yieyu_expander *e);

/**
 * 整组参数下发：mode 0/1，threshold_db -60..0，ratio 1..10，
 * attack_ms 0.1..100，release_ms 10..1000。任一非有限或模式非法
 * 整组拒绝保持旧值；有限值钳制到合法区间。
 * @return 1 接受，0 拒绝
 */
int yieyu_expander_set_params(yieyu_expander *e, int mode,
                              float threshold_db, float ratio,
                              float attack_ms, float release_ms);

/** 清空包络状态（seek/切歌；任意线程，只置标志） */
void yieyu_expander_reset(yieyu_expander *e);

/**
 * 处理一块交错 PCM16，in == out（就地）与 in != out 均可。
 * 关闭时逐字节直通；增益为 0dB 的帧逐样本原样。
 * @return 处理帧数；参数非法返回 0。单音频线程调用，零分配零锁。
 */
int yieyu_expander_process_i16(yieyu_expander *e, const int16_t *in,
                               int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_EXPANDER_ABI_H */
