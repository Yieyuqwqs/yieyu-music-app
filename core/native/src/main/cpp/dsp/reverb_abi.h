#ifndef YIEYU_REVERB_ABI_H
#define YIEYU_REVERB_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 混响的 C ABI（内核见 reverb.h，纯 C++17）。
 * 接口按"效果器"定义：将来换卷积内核时，这一层与上层都不用改。
 */
typedef struct yieyu_reverb yieyu_reverb;

/** 采样率 8k..192k，声道 1..8；失败返回 NULL */
yieyu_reverb *yieyu_reverb_create(int sample_rate, int channels);
void yieyu_reverb_destroy(yieyu_reverb *r);

/** 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间 */
void yieyu_reverb_set_preset(yieyu_reverb *r, int preset);
/** 湿声量 0..1 */
void yieyu_reverb_set_wet(yieyu_reverb *r, float wet);
/** 关 = 逐字节直通 */
void yieyu_reverb_set_enabled(yieyu_reverb *r, int on);
void yieyu_reverb_reset(yieyu_reverb *r);

/** 当前预设（给自检用） */
int yieyu_reverb_preset(yieyu_reverb *r);

/** @return 处理的帧数 */
int yieyu_reverb_process_i16(yieyu_reverb *r, const int16_t *in, int16_t *out, int sample_count);

#ifdef __cplusplus
}
#endif

#endif
