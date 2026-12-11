#ifndef YIEYU_AUDIO_ENGINE_H
#define YIEYU_AUDIO_ENGINE_H

#include <stdint.h>

/* 纯 C ABI：C 和 C++ 都能直接调用，也方便以后换实现 */
#ifdef __cplusplus
extern "C" {
#endif

/**
 * 计算频谱。out_bins 全部先清零，部分 bin 时尾部为 0 不残留旧值。
 * @param pcm         交错 PCM16 样本
 * @param sample_count 样本总数（= 帧数 * 声道数）
 * @param channels     声道数（1..8）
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

/* ------------------------------------------------------------------ */
/* 会话式处理（P3）                                                     */
/*                                                                    */
/* 音频线程只做三件事：可选增益、环形缓冲入队、统计。FFT 不在音频线程里 —— */
/* 由 UI 线程调 yieyu_analyze_bins 来取。这是从 Yieyu-music-lxsp 的      */
/* VisualizerTap 学到的关键：音频回调越短越安全。                        */
/* ------------------------------------------------------------------ */

#define YIEYU_SESSION_RING_CAPACITY 16384

typedef struct yieyu_session yieyu_session;

typedef struct {
    float peak;    /**< 本块峰值 0..1 */
    float rms;     /**< 本块均方根 0..1 */
    int   silent;  /**< 1 = 全零。用来判断"有进度但没数据" */
    int   samples; /**< 本块样本数（含所有声道） */
} yieyu_block_stats;

/** 创建会话；失败返回 NULL。sample_rate 只接受 8000..192000、
 *  channels 1..8、bin_count 1..8192，不支持返回 NULL（不假开）。
 *  fft_size 收成 [64,8192] 内的 2 的幂。destroy 后指针失效，
 *  但与 process 并发销毁安全（内部引用计数延迟回收），重复 destroy 安全。 */
yieyu_session *yieyu_session_create(int sample_rate, int channels, int fft_size, int bin_count);
void yieyu_session_destroy(yieyu_session *session);

/**
 * 处理一块 PCM16。
 *
 * @param in        输入样本（交错）
 * @param sample_count 样本总数（= 帧数 * 声道数）
 * @param out       输出缓冲；**可为 NULL（只分析不输出）**
 * @param gain      增益系数；NaN/Inf/0/负数回退 1.0（不整块静音）
 * @param apply_gain 0 = 不碰样本。此时 out 与 in 逐字节一致（走 memcpy），
 *                   这是"抽头绝不吃声音"的硬保证
 * @param stats     可为 NULL
 */
void yieyu_process_block(yieyu_session *session,
                         const int16_t *in, int sample_count,
                         int16_t *out,
                         float gain, int apply_gain,
                         yieyu_block_stats *stats);

/**
 * 把均衡器挂到这个会话上（P2-①）。
 *
 * enabled = 0 时**逐字节透传**（只做 memcpy），这样"EQ 关掉就一定不改变声音"。
 * 增益表单位是 dB：bands=10 或 count=10 走十段链路，其余按 31 段处理，
 * 不足按 0dB 补齐。
 * 首次启用时按会话的采样率/声道数创建 EQ 内核（热路径不分配）。
 */
void yieyu_session_set_eq(yieyu_session *session, int enabled, int bands,
                          const float *gains_db, int count);

/**
 * 把"味精"（模拟黑胶 / 胆机）挂到这个会话上（P2-②）。
 *
 * enabled = 0 时**完全旁路**（只做 memcpy），保证"关掉就一个样本都不改"。
 * amount 是味精总量 0..1；其余开关是那几味"料"的具体成分。
 * 首次启用时按会话的采样率/声道数创建内核（热路径不分配）。
 */
void yieyu_session_set_vinyl(yieyu_session *session, int enabled, float amount,
                             int tube, int noise, int wow, int lpf);

/** 混响：preset 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间；wet 0..1 */
void yieyu_session_set_reverb(yieyu_session *session, int preset, float wet);

/**
 * 干/湿双音量（老项目的「原声音量 / 效果音量」）。
 * wet_gain 允许到 2.4（240%）：卷积按 -58dBFS 归一化后本身偏轻。
 */
void yieyu_session_set_reverb_mix(yieyu_session *session, float dry, float wet_gain);

/** 当前混响预设（0 = 关） */
int yieyu_session_reverb_preset(yieyu_session *session);

/**
 * 装载脉冲响应（wav 字节）。返回 1 成功；0 失败（上层据此回退算法混响）。
 * 失败保留旧 IR；preset=0 时装载不擅自启用卷积；channels>2 返回 0
 * （立体声卷积不支持多声道）。成功后再开混响走真实卷积。
 */
int yieyu_session_load_ir(yieyu_session *session, const unsigned char *bytes, int size);

/** 是否已装好 IR（1 = 卷积可用） */
int yieyu_session_ir_ready(yieyu_session *session);

/**
 * 卷积诊断：out[5] = {就绪, 启用, 分区数, 已处理块数, 最近湿声峰值}
 * 真机排查"开了没效果"先看这里：全 0 就是根本没跑。
 */
void yieyu_session_conv_debug(yieyu_session *session, int *out, int count);



/** 环绕：mode 0=关 1=声场 2=沉浸 3=旋转；amount 0..1；speed 0.02..0.60Hz */

void yieyu_session_set_surround(yieyu_session *session, int mode, float amount, float speed);

/**
 * 头追空间音频（HRTF 双耳渲染，Steam Audio）。
 * 返回 0 表示这轮不可用（没链上 SDK / 不是立体声 / 初始化失败），
 * 调用方必须如实告诉用户"不可用"，而不是静默没效果。
 */
int yieyu_session_set_hrtf(yieyu_session *session, int on);
/** 头部朝向 right(3)+up(3)+ahead(3)，与 Steam Audio 监听者坐标系一致 */
void yieyu_session_set_hrtf_listener(yieyu_session *session, const float *values);
int yieyu_session_hrtf_ready(yieyu_session *session);
/** [0]=可用 [1]=块数 [2]=最近左右差 [3]=被清零样本 */
void yieyu_session_hrtf_debug(yieyu_session *session, int *out, int count);


/** 当前环绕模式（0 = 关）。给自检用。 */
int yieyu_session_surround_mode(yieyu_session *session);

/** 当前是否启用味精（1 = 启用）。给自检用。 */
int yieyu_session_vinyl_enabled(yieyu_session *session);


/**
 * 处理耗时统计（真实设备上判断"会不会爆音"的唯一硬指标）。
 *
 * 音频线程每块的处理时间必须远小于块本身的播放时长（比如 1024 帧 @44.1k ≈ 23ms）。
 * 一旦某块处理超过预算，AudioTrack 就会 underrun —— 听感上就是咔哒声/断续。
 */
typedef struct yieyu_process_timing {
    unsigned long long blocks;     /* 处理过的块数 */
    unsigned long long last_ns;    /* 最近一块耗时（纳秒） */
    unsigned long long max_ns;     /* 最大一块耗时 */
    unsigned long long total_ns;   /* 累计耗时 */
    long long over_budget;         /* 超过预算的次数（预算 = 块播放时长的一半） */
    double budget_ns;              /* 最近一块的预算（纳秒） */
} yieyu_process_timing;

/** 取耗时统计；指针为 NULL 时忽略 */
void yieyu_session_get_timing(yieyu_session *session, yieyu_process_timing *out);


/** 当前是否启用 EQ（1 = 启用）。给自检用。 */
int yieyu_session_eq_enabled(yieyu_session *session);

/**
 * 由 UI 线程调用：把环形缓冲里最新的一段做 FFT + 分带，写入 out_bins。
 * 返回写入的 bin 数；没有新数据或样本不足一帧时返回 0（调用方据此跳过这一帧）。
 */
int yieyu_analyze_bins(yieyu_session *session, float *out_bins, int max_bins);

/* ------------------------------------------------------------------ */
/* 假无损鉴别器（挂在这个会话上，跟播放同一条音频流）                    */
/* ------------------------------------------------------------------ */

/* 槽位数不在这里定义：只在 dsp/lossless_probe_abi.h 里有一份（规则 39 会查重复定义） */
#include "dsp/lossless_probe_abi.h"

#ifdef __cplusplus
/* 这个头也被 pcm_utils.c（纯 C）包含，所以断言只能放在 C++ 分支里 */
static_assert(YIEYU_LOSSLESS_SLOTS == 8,
              "槽位数必须与 LosslessReport.SLOTS(Kotlin) 一致，改了要同步三处");
#endif

/**
 * 取一次统计。**内部会先抽干环形缓冲里的 FFT 帧**（最多 16 帧），
 * 所以这是"分析线程"接口：不要从音频回调里调。
 *
 * out 顺序：[0] cutoff_hz [1] drop_db [2] confidence [3] verdict [4] frames
 *          [5] seconds [6] score(0~100) [7] hard_edge（映射只在 LosslessProbe::fill_slots）
 * @return 写入槽数；没数据/参数非法返回 0（调用方不得当作"已判定"）
 */
int yieyu_session_lossless_poll(yieyu_session *session, double *out, int capacity);

/** 清空统计（切歌时调；换格式会重建会话，不用手动清） */
void yieyu_session_lossless_reset(yieyu_session *session);

/* ---- Steam Audio（可选依赖）---- */
/** 编译期是否链接了 Steam Audio：1 = 链上了 */
int yieyu_phonon_available(void);
/** STEAMAUDIO_VERSION；stub 时为 0 */
int yieyu_phonon_version(void);
/** 真正建一次上下文：1 成功 / -1 失败 / 0 stub */
int yieyu_phonon_smoke(void);

/** 引擎自检信息 */
const char *yieyu_engine_version(void);

#ifdef __cplusplus
}
#endif

#endif /* YIEYU_AUDIO_ENGINE_H */
