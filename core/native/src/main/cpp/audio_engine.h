#ifndef YIEYU_AUDIO_ENGINE_H
#define YIEYU_AUDIO_ENGINE_H

#include <stdint.h>

/* 纯 C ABI：C 和 C++ 都能直接调用，也方便以后换实现 */
#ifdef __cplusplus
extern "C" {
#endif

/** 计算频谱。out_bins 全部先清零，部分 bin 时尾部为 0 不残留旧值。 */
int yieyu_spectrum_pcm16(const int16_t *pcm, int sample_count, int channels,
                         int fft_size, float *out_bins, int bin_count);

/** 就地乘增益并做硬限幅。增益契约：0/负数/NaN/Inf 回退 1.0 不改样本
 * （与会话层同口径，静音走音量通路不要传 0）。适合「确定不削顶」的场合与单测。 */
void yieyu_apply_gain(int16_t *pcm, int sample_count, float gain);

/** 就地乘增益 + 软限幅：0.8 满量程内保持线性，超过后按 tanh 曲线压缩。播放链路用这个（gain >
 * 1 时不至于把波形削成方波）。 */
void yieyu_apply_gain_soft(int16_t *pcm, int sample_count, float gain);

/** 峰值电平 0..1，用来做 VU / 呼吸灯 */
float yieyu_peak_level(const int16_t *pcm, int sample_count, int channels);

/* 会话式处理（P3）；音频线程只做三件事：可选增益、环形缓冲入队、
 * 统计。FFT 不在音频线程里 ——由 UI 线程调 yieyu_analyze_bins 来取。 */

#define YIEYU_SESSION_RING_CAPACITY 16384

typedef struct yieyu_session yieyu_session;

typedef struct {
    float peak;    /**< 本块峰值 0..1 */
    float rms;     /**< 本块均方根 0..1 */
    int   silent;  /**< 1 = 全零。用来判断"有进度但没数据" */
    int   samples; /**< 本块样本数（含所有声道） */
} yieyu_block_stats;

/** 创建会话；失败返回 NULL。sample_rate 只接受 8000..192000、 channels 1..8、
 * bin_count 1..8192，不支持返回 NULL（不假开）。 */
yieyu_session *yieyu_session_create(int sample_rate, int channels, int fft_size, int bin_count);
void yieyu_session_destroy(yieyu_session *session);

/** 处理一块 PCM16。 */
int yieyu_process_block(yieyu_session *session,
                         const int16_t *in, int sample_count,
                         int16_t *out,
                         float gain, int apply_gain,
                         yieyu_block_stats *stats);

/** 把均衡器挂到这个会话上（P2-①）。enabled = 0 时逐字节透传（只做 memcpy），
 * 这样"EQ 关掉就一定不改变声音"。 */
void yieyu_session_set_eq(yieyu_session *session, int enabled, int bands,
                          const float *gains_db, int count);

/** 把"味精"（模拟黑胶 / 胆机）挂到这个会话上（P2-②）。enabled = 0 时完全旁路（只做 memcpy），
 * 保证"关掉就一个样本都不改"。 */
void yieyu_session_set_vinyl(yieyu_session *session, int enabled, float amount,
                             int tube, int noise, int wow, int lpf);

/** 混响：preset 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间；wet 0..1 */
void yieyu_session_set_reverb(yieyu_session *session, int preset, float wet);

/** 干/湿双音量（老项目的「原声音量 / 效果音量」）。wet_gain 允许到 2.4（240%）：
 * 卷积按 -58dBFS 归一化后本身偏轻。 */
void yieyu_session_set_reverb_mix(yieyu_session *session, float dry, float wet_gain);

/** 当前混响预设（0 = 关） */
int yieyu_session_reverb_preset(yieyu_session *session);

/** 装载脉冲响应（wav 字节）。返回 1 成功；0 失败（上层据此回退算法混响）。失败保留旧 IR；
 * preset=0 时装载不擅自启用卷积；channels>2 返回 0 （立体声卷积不支持多声道）。 */
int yieyu_session_load_ir(yieyu_session *session, const unsigned char *bytes, int size);

/** 是否已装好 IR（1 = 卷积可用） */
int yieyu_session_ir_ready(yieyu_session *session);

/** 卷积诊断：out[5] = {就绪, 启用, 分区数, 已处理块数, 最近湿声峰值}真机排查"开了没效果"先看这里：
 * 全 0 就是根本没跑。 */
void yieyu_session_conv_debug(yieyu_session *session, int *out, int count);



/** 环绕：mode 0=关 1=声场 2=沉浸 3=旋转；amount 0..1；speed 0.02..0.60Hz */

void yieyu_session_set_surround(yieyu_session *session, int mode, float amount, float speed);

/** 头追空间音频（HRTF 双耳渲染，Steam Audio）。返回 0 表示这轮不可用（没链上 SDK / 不
 * 是立体声 / 初始化失败），调用方必须如实告诉用户"不可用"，而不是静默没效果。 */
int yieyu_session_set_hrtf(yieyu_session *session, int on);
/** 头部朝向 right(3)+up(3)+ahead(3)，与 Steam Audio 监听者坐标系一致 */
void yieyu_session_set_hrtf_listener(yieyu_session *session, const float *values);
int yieyu_session_hrtf_ready(yieyu_session *session);
/** [0]=可用 [1]=块数 [2]=最近左右差 [3]=被清零样本 */
void yieyu_session_hrtf_debug(yieyu_session *session, int *out, int count);


/** 当前环绕模式（0 = 关）。给自检用。 */
int yieyu_session_surround_mode(yieyu_session *session);

/* 第一波四内核的会话接线（人声 / R128 响度 / 假无损）波形+静音不进会话：它们要整曲绝对帧位置。 */

/** 人声：mode 0=原唱 1=伴奏 2=人声增强，strength 0..1（非有限拒绝）。插在主增益之后、
 * 味精/EQ 之前（先分离再染色/均衡，顺序反了 EQ 会把掩蔽边界一起推，分离更脏）。 */
int yieyu_session_set_vocal(yieyu_session *session, int mode, float strength);

/** 修复（去削波 + 降噪）：两项各开关+强度 0..1（非有限整组拒绝）。插在主增益之后、人声之前：源信号先修好，
 * 后面的分离/均衡/压缩才不会把削波谐波与底噪一起放大。 */
int yieyu_session_set_restore(yieyu_session *session, int declip_enabled,
                              float declip_strength, int denoise_enabled,
                              float denoise_strength);

/** 耳机校正 EQ：enabled + 型号 id（曲线表见 dsp/headphone_profiles.h，
 * AutoEq 数据）+ 强度 0..1（缩放全部增益）。 */
int yieyu_session_set_headphone_eq(yieyu_session *session, int enabled,
                                   int profile, float strength);

/** Crossfeed（BS2B 式串音）：strength 0..1，0 = 关。插在环绕/HRTF 之后、
 * 耳机校正之前（耳机端声像修正，与 HRTF 双耳渲染是两种空间化手段，建议二选一，叠加会互相打架）。 */
int yieyu_session_set_crossfeed(yieyu_session *session, float strength);

/** 8D 旋转（声源绕头双耳渲染）：enabled + 速度 Hz（0.02..0.5，
 * 一圈 2..50 秒）+ 强度 0..1。 */
int yieyu_session_set_orbit8d(yieyu_session *session, int enabled,
                              float speed_hz, float strength);

/** 相位/电平分析快照（专业分析仪）：stats_out[9] ={peakL dB, peakR dB,
 * rmsL dB, rmsR dB, 相关系数 -1..1,声像平衡 -1..1, 中/侧比 dB, 波峰因数 dB, valid 0/1}；gonio_out 写至多 max_points 个李萨如点 (x=侧, y=中)。 */
int yieyu_session_analyze_stereo(yieyu_session *session, float *stats_out,
                                 int stats_count, float *gonio_out,
                                 int max_points);

/** R128 响度快照（会话侧镜像 dsp/loudness_abi.h 的同名字段） */
typedef struct yieyu_session_loudness {
    double momentary_lufs;   /**< 400ms 滑窗；无信号为 -inf */
    double short_term_lufs;  /**< 3s 滑窗；无信号为 -inf */
    double integrated_lufs;  /**< 两段门限；喂满首个 400ms 块前为 -inf */
    double true_peak_dbtp;   /**< 4x 过采样真峰值 */
    double sample_peak_dbfs; /**< 样本峰值 */
    double duration_seconds; /**< 已喂时长（增益前的原始输入） */
    unsigned long long frames;
    unsigned long long gated_blocks;
} yieyu_session_loudness;

/** 取响度快照（非音频线程，可与 process 并发）。喂的是增益前的原始输入：自己施加的均衡增益不能把测量带偏，
 * 否则增益控制会追着自己的尾巴跑。@return 1 = 已写入 out；0 = 会话/内核不可用； */
int yieyu_session_loudness_snapshot(yieyu_session *session,
                                    yieyu_session_loudness *out);

/** 假无损判决（会话侧镜像 dsp/lossless_abi.h；verdict 0=未知 1=大概率真无损
 *  2=疑似320k 3=疑似中低码率 4=高频自然衰减判不了） */
typedef struct yieyu_session_lossless {
    float cutoff_hz;        /**< 边缘估计；未知为 0，不展示 */
    float drop_db;          /**< 跌落深度；未知为 0 */
    int confidence;         /**< 0..100，对结论的确定度 */
    int verdict;
    float analyzed_seconds; /**< 已累积时长，未知时界面据此显示进度 */
} yieyu_session_lossless;

/** 取假无损判决（非音频线程）。喂的同样是增益/效果前的原始输入，声道 >2 时不喂（内核只收 1/2 声道），判决恒未知、
 * 已分析 0 秒。@return 1 = 已写入 out；0 = 会话/内核不可用； */
int yieyu_session_lossless_report(yieyu_session *session,
                                  yieyu_session_lossless *out);

/** 清空分析累积（响度 + 假无损）：切歌/seek 时调，否则上一首的 Integrated/频谱会算到下一首
 * 头上。 */
void yieyu_session_reset_analysis(yieyu_session *session);

/** 四段压缩 + 激励器：LR4 分频（200Hz/1kHz/4kHz）软拐点压缩 +谐波激励 + 末端软限幅。 */
int yieyu_session_set_multiband(yieyu_session *session, int enabled,
                                const float *gain_db,
                                const float *threshold_db,
                                const float *ratio, float exciter);

/** 当前是否启用多段压缩（1 = 启用）。给自检用。 */
int yieyu_session_multiband_enabled(yieyu_session *session);

/** 动态范围扩展器：mode 0 向下扩展（压低阈值以下，最大衰减 30dB） 1 向上扩展（抬高阈值以上，
 * 最大增益 +12dB + 软限幅）；threshold_db -60..0，ratio 1..10。 */
int yieyu_session_set_expander(yieyu_session *session, int enabled,
                               int mode, float threshold_db, float ratio,
                               float attack_ms, float release_ms);

/** 当前是否启用扩展器（1 = 启用）。给自检用。 */
int yieyu_session_expander_enabled(yieyu_session *session);

/** 空气感激励：enabled + 强度 0..1。侧链高通+受控饱和+谱折叠补高频亮度，
 * 动态高频保护+软限幅；插在多段压缩之后、混响之前。不是无损还原。 */
int yieyu_session_set_air(yieyu_session *session, int enabled, float amount);

/** 当前是否启用空气感（1 = 启用）。给自检用。 */
int yieyu_session_air_enabled(yieyu_session *session);

/** 房间声学修正 EQ：扫频测量生成的 31 段校正曲线（dB，count 不足补 0、超出截断，非有限段按 0 处理，
 * 增益钳在 -12..+6 防爆音）。 */
int yieyu_session_set_room_eq(yieyu_session *session, int enabled,
                              const float *gains_db, int count);

/** 处理耗时统计（真实设备上判断"会不会爆音"的唯一硬指标）。音频线程每块的处理时间必须远小于块本身的播放时长（
 * 比如 1024 帧 @44.1k ≈ 23ms）。 */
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

/** 由 UI 线程调用：把环形缓冲里最新的一段做 FFT + 分带，写入 out_bins。返回写入的 bin 数；
 * 没有新数据或样本不足一帧时返回 0（调用方据此跳过这一帧）。 */
int yieyu_analyze_bins(yieyu_session *session, float *out_bins, int max_bins);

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
