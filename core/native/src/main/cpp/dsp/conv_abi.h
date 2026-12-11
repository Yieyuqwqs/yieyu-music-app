#ifndef YIEYU_CONV_ABI_H
#define YIEYU_CONV_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * 卷积混响的 C ABI（内核见 convolver.h + wav_reader.h）。
 * 接口按"效果器"定义：上层只关心 preset 与 wet，不关心内部是卷积还是算法。
 */
typedef struct yieyu_conv yieyu_conv;

/** sample_rate 8000..192000，channels 1..2（立体声卷积）；不支持返回 NULL */
yieyu_conv *yieyu_conv_create(int sample_rate, int channels);
void yieyu_conv_destroy(yieyu_conv *c);

/**
 * 从 wav 字节装载脉冲响应。新 IR 在发布前完整建好并原子替换，
 * 失败时旧 IR 原样保留；时长 >4s / 文件 >64MB 在分配前拒绝。
 * 启用状态跟随当前 enabled 目标，装载本身不擅自 enable。
 * @return 1 = 成功；0 = 失败（格式不支持/数据损坏）——调用方必须回退到算法混响
 */
int yieyu_conv_load_wav(yieyu_conv *c, const uint8_t *bytes, int size);

/** 是否已就绪（有可用 IR） */
int yieyu_conv_ready(yieyu_conv *c);

/**
 * 当前是否还在处理（1 = 开，0 = 已关且湿声已淡到 0）。
 * 关混响是先淡出再真关，所以上层要查这个才知道"淡完了没有"。
 */
int yieyu_conv_enabled(yieyu_conv *c);

/** 干湿：0 = 纯干声，1 = 纯湿声（内部映射到效果音量 0~240%） */
void yieyu_conv_set_wet(yieyu_conv *c, float wet);

/**
 * 干/湿双音量（老项目的「原声音量 / 效果音量」）。
 * @param dry 0~1；@param wet_gain 0~2.4（240%）
 */
void yieyu_conv_set_mix(yieyu_conv *c, float dry, float wet_gain);

void yieyu_conv_set_enabled(yieyu_conv *c, int on);
void yieyu_conv_reset(yieyu_conv *c);

/** @return 处理的帧数；未就绪时逐字节直通 */
int yieyu_conv_process_i16(yieyu_conv *c, const int16_t *in, int16_t *out, int sample_count);

/**
 * 诊断：把内部状态填进 out[5]
 *   [0] 就绪  [1] 启用  [2] 分区数  [3] 已处理块数  [4] 最近一块湿声峰值
 * 真机排查"开了没效果"时，先看这几个数：全 0 说明根本没跑。
 */
void yieyu_conv_debug(yieyu_conv *c, int *out, int count);


#ifdef __cplusplus
}
#endif

#endif
