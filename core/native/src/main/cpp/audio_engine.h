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
 * @return 1 = 已处理（out 非 NULL 时已写满）；0 = 会话已销毁/
 *         参数非法，out 未被写过，调用方必须自己回退直传，
 *         绝不能把未写的输出当成功送出去（静音/旧样本）。
 */
int yieyu_process_block(yieyu_session *session,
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

/* ------------------------------------------------------------------ */
/* 第一波四内核的会话接线（人声 / R128 响度 / 假无损）                  */
/* 波形+静音不进会话：它们要整曲绝对帧位置，由 Kotlin 侧                */
/* SpectrumAudioProcessor 持 NativeWaveform/NativeSilence 直接喂。      */
/* ------------------------------------------------------------------ */

/**
 * 人声：mode 0=原唱 1=伴奏 2=人声增强，strength 0..1（非有限拒绝）。
 * 插在主增益之后、味精/EQ 之前（先分离再染色/均衡，顺序反了 EQ 会把
 * 掩蔽边界一起推，分离更脏）。
 *
 * 延迟取舍（常驻 vs 旁路的折中，听感优先）：
 * - 本会话从未启用过人声时 mode=0 **完全不调用内核**：零延迟、零 CPU、
 *   歌词时钟与音频严格对齐（默认路径不受影响）；
 * - 一旦启用过（mode!=0），本会话余生**常驻调用**（切回原唱也走内核的
 *   2048 帧延迟线逐字节干声）：模式之间切换只有增益平滑，没有 46ms
 *   时间跳变/重复片段。代价是启用后音频恒比进度/歌词时钟晚约 46ms
 *   （44.1/48k；采样率越高帧数越多、时长恒约 46ms），小于进度 tick
 *   250ms 与歌词行粒度，不做时钟补偿——补偿要动 positionMs 会连带
 *   污染进度条/seek/A-B/定时，得不偿失，如实标注即可。
 * - 首次启用那一刻会出现一次 46ms 后跳（延迟线从静音填起），
 *   seek/切歌 flush 重建会话后回到「未启用」状态：若当时 mode=0
 *   延迟随之消失，跳变被 seek/切歌本身掩盖。
 * 单声道内核逐字节直通、延迟 0（无法分离，界面须如实标注）。
 * @return 1 = 已下发；0 = 参数非法/内核建不起来（旧设置保留）
 */
int yieyu_session_set_vocal(yieyu_session *session, int mode, float strength);

/**
 * 修复（去削波 + 降噪）：两项各开关+强度 0..1（非有限整组拒绝）。
 * 插在主增益之后、人声之前：源信号先修好，后面的分离/均衡/压缩
 * 才不会把削波谐波与底噪一起放大。延迟取舍同人声：从未启用过
 * （两项都关）完全不调用内核，零延迟零 CPU；一旦启用过，本会话
 * 余生常驻调用（两项都关也走内核 2048 帧延迟线逐字节干声，约
 * 46ms@44.1/48k），开关切换只有干湿平滑、没有时间跳变；flush
 * 重建会话后回到「未启用」状态。去削波开启时湿声整体留约 1.7dB
 * 余量给修复峰值（强度 1 时），界面须如实标注。
 * @return 1 = 已下发；0 = 参数非法/内核建不起来（旧设置保留）
 */
int yieyu_session_set_restore(yieyu_session *session, int declip_enabled,
                              float declip_strength, int denoise_enabled,
                              float denoise_strength);

/**
 * 耳机校正 EQ：enabled + 型号 id（曲线表见 dsp/headphone_profiles.h，
 * AutoEq 数据）+ 强度 0..1（缩放全部增益）。
 * 插在效果链最末（Crossfeed 之后）：校正是耳机这一端的修正，
 * 前面所有效果的产物都该被校正。从未启用时不建内核、零成本；
 * 启用过后常驻调用，关闭/强度 0 时内核淡出后逐字节直通。
 * @return 1 = 已下发；0 = 参数非法/内核建不起来（旧设置保留）
 */
int yieyu_session_set_headphone_eq(yieyu_session *session, int enabled,
                                   int profile, float strength);

/**
 * Crossfeed（BS2B 式串音）：strength 0..1，0 = 关。
 * 插在环绕/HRTF 之后、耳机校正之前（耳机端声像修正，与 HRTF
 * 双耳渲染是两种空间化手段，建议二选一，叠加会互相打架）。
 * 中置/单声道内容恒等。从未启用时不建内核；启用过后常驻，
 * 强度归零后逐字节直通。
 * @return 1 = 已下发；0 = 参数非法/内核建不起来（旧设置保留）
 */
int yieyu_session_set_crossfeed(yieyu_session *session, float strength);

/**
 * 8D 旋转（声源绕头双耳渲染）：enabled + 速度 Hz（0.02..0.5，
 * 一圈 2..50 秒）+ 强度 0..1。插在环绕/HRTF 之后、Crossfeed
 * 之前（它自己就是空间化，之后只剩耳机端修正）。与环绕「旋转」
 * 叠加会互相打架，界面上二选一提示。从未启用不建内核；启用过
 * 常驻，关闭后强度平滑归零逐字节直通。单声道素材直通。
 * @return 1 = 已下发；0 = 参数非法/内核建不起来（旧设置保留）
 */
int yieyu_session_set_orbit8d(yieyu_session *session, int enabled,
                              float speed_hz, float strength);

/**
 * 相位/电平分析快照（专业分析仪）：stats_out[9] =
 * {peakL dB, peakR dB, rmsL dB, rmsR dB, 相关系数 -1..1,
 *  声像平衡 -1..1, 中/侧比 dB, 波峰因数 dB, valid 0/1}；
 * gonio_out 写至多 max_points 个李萨如点 (x=侧, y=中)。
 * 数据来自会话立体声抽头环（效果后输出，与频谱抽头同一会话、
 * 同一 SPSC 纪律）；无新数据返回 0，调用方跳过这一帧。
 * UI 线程节流调用（约 15fps），音频线程只写环不跑统计。
 * @return 写入的李萨如点数；0 = 无新数据/不可用
 */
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

/**
 * 取响度快照（非音频线程，可与 process 并发）。
 * 喂的是**增益前的原始输入**：自己施加的均衡增益不能把测量带偏，
 * 否则增益控制会追着自己的尾巴跑。
 * @return 1 = 已写入 out；0 = 会话/内核不可用
 */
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

/**
 * 取假无损判决（非音频线程）。喂的同样是增益/效果前的原始输入，
 * 声道 >2 时不喂（内核只收 1/2 声道），判决恒未知、已分析 0 秒。
 * @return 1 = 已写入 out；0 = 会话/内核不可用
 */
int yieyu_session_lossless_report(yieyu_session *session,
                                  yieyu_session_lossless *out);

/**
 * 清空分析累积（响度 + 假无损）：切歌/seek 时调，否则上一首的
 * Integrated/频谱会算到下一首头上。只置内核的待清标志，下一次
 * process_block 在音频线程真正清；清之前快照如实报空。
 * 不动人声/EQ 等效果状态（那是 flush 重建会话的事）。
 */
void yieyu_session_reset_analysis(yieyu_session *session);

/**
 * 四段压缩 + 激励器：LR4 分频（200Hz/1kHz/4kHz）软拐点压缩 +
 * 谐波激励 + 末端软限幅。插在 EQ 之后、混响之前（先把动态与音色
 * 整形好，再喂空间效果；反过来混响尾巴会被压缩器泵动）。
 * gain_db/threshold_db/ratio 各 4 个（段序 低/中低/中高/高），
 * exciter 0..1。enabled=0 时会话完全不调用内核（逐字节直通）；
 * 首次启用才建内核。任一参数非有限整组拒绝、旧设置保留。
 * @return 1 = 已下发；0 = 参数非法/内核建不起来
 */
int yieyu_session_set_multiband(yieyu_session *session, int enabled,
                                const float *gain_db,
                                const float *threshold_db,
                                const float *ratio, float exciter);

/** 当前是否启用多段压缩（1 = 启用）。给自检用。 */
int yieyu_session_multiband_enabled(yieyu_session *session);

/**
 * 动态范围扩展器：mode 0 向下扩展（压低阈值以下，最大衰减 30dB）
 * 1 向上扩展（抬高阈值以上，最大增益 +12dB + 软限幅）；
 * threshold_db -60..0，ratio 1..10，attack_ms 0.1..100，
 * release_ms 10..1000，6dB 软拐点。
 * 插在 EQ 之后、多段压缩之前：先扩展再压缩——向下扩展先压底噪，
 * 多段压缩的 makeup/激励才不会把底噪抬起来；向上扩展的峰值由
 * 多段压缩软限幅兜底。两者可共存但方向相反（放大 vs 压小动态），
 * 同时拉满互相抵消，界面如实标注、不互斥。
 * enabled=0 时会话完全不调用内核（逐字节直通）；首次启用才建内核。
 * 任一参数非有限/模式非法整组拒绝、旧设置保留。
 * @return 1 = 已下发；0 = 参数非法/内核建不起来
 */
int yieyu_session_set_expander(yieyu_session *session, int enabled,
                               int mode, float threshold_db, float ratio,
                               float attack_ms, float release_ms);

/** 当前是否启用扩展器（1 = 启用）。给自检用。 */
int yieyu_session_expander_enabled(yieyu_session *session);

/**
 * 房间声学修正 EQ：扫频测量生成的 31 段校正曲线（dB，count 不足
 * 补 0、超出截断，非有限段按 0 处理，增益钳在 -12..+6 防爆音）。
 * 用第二个 EQ31 内核实例（自带 headroom 预衰减），与用户 31 段 EQ
 * 互不覆盖。插在链尾（耳机校正之后）：房间修正作用于最终送进
 * 房间的全部声音（混响尾巴也在内）。从未启用不建内核、零成本；
 * 启用过后常驻调用，关闭时内核交叉淡出后逐字节直通。
 * @return 1 = 已下发；0 = 参数非法/内核建不起来（旧设置保留）
 */
int yieyu_session_set_room_eq(yieyu_session *session, int enabled,
                              const float *gains_db, int count);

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
