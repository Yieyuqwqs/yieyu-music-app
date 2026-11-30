/*
 * 会话式音频处理（P3）。
 *
 * ## 架构来自哪里
 * Yieyu-music-lxsp/android/sound-effects/VisualizerTap：
 * **音频线程不要在回调里做 FFT**。这里把职责切成两半：
 *
 *   音频线程  yieyu_process_block → 可选增益 + 环形缓冲 + 统计（无分支、无分配）
 *   UI 线程   yieyu_analyze_bins  → 取最近一帧做 FFT + 分带
 *
 * ## 为什么带 extern "C"
 * 那是**链接约定**（关掉 C++ 名字改编），不是"用 C 写"。
 * 内核仍是 C++17：缓冲区用 std::vector，生命周期靠 RAII，
 * 没有一处手写 malloc/free —— 中途返回或抛异常都不会漏。
 *
 * ## 抽头不吃声音的硬保证
 * apply_gain = 0 时只做一次 memcpy，不存在任何会改动样本的代码路径。
 */
#include "audio_engine.h"
#include "eq31_abi.h"
#include "conv_abi.h"
#include "hrtf_abi.h"

#include "reverb_abi.h"

#include "surround_abi.h"

#include "vinyl_abi.h"

#include "lossless_probe.h"

#include <memory>


#include <cmath>
#include <cstdint>
#include <ctime>
#include <new>
#include <vector>


struct yieyu_session {
    int sample_rate = 0;
    int channels = 1;
    int fft_size = 1024;
    int bin_count = 0;

    /* 单声道混音后的样本（环形），以及分析时用来把窗口拉平的缓冲 */
    std::vector<int16_t> ring;
    std::vector<int16_t> fft_block;

    /* 假无损鉴别器：常驻（不吃声音，只读输入做统计），音频线程只喂不做 FFT */
    std::unique_ptr<yieyu::LosslessProbe> lossless;

    /* 味精（黑胶/胆机）：按需创建，关闭时一个样本都不动 */
    yieyu_vinyl *vinyl = nullptr;
    int vinyl_enabled = 0;

    /* 环绕：mode 0 = 关闭（不创建内核，逐字节透传） */
    yieyu_surround *surround = nullptr;
    int surround_mode = 0;

    /* 混响：preset 0 = 关闭（不创建内核，逐字节透传） */
    yieyu_reverb *reverb = nullptr;
    int reverb_preset = 0;
    /* 卷积混响：装了 IR 就走它，没装就回退上面的算法混响 */
    yieyu_conv *conv = nullptr;
    float reverb_wet = 0.35f;
    /* 1 = 正在"淡出到关"：等湿声淡到 0 再把 reverb_preset 置 0，
     * 否则一刀切断就是一声咔（用户报的换房间和关混响噪音同源） */
    int conv_fade = 0;

    /* 头追空间音频（HRTF）：放在最后一级，双耳渲染。
     * 没有 Steam Audio SDK 时创建失败 → 开关点不动，UI 如实显示"不可用"，
     * 绝不假装有效果（老项目的教训就是 stub 装成功）。 */
    yieyu_hrtf *hrtf = nullptr;
    int hrtf_enabled = 0;





    /* 31 段 EQ（P2-①）：按需创建，启用时才处理样本 */
    yieyu_eq31 *eq = nullptr;
    int eq_enabled = 0;
    int eq_bands = 31;
    float eq_gains[31] = {0};

    int ring_write = 0;
    unsigned long long written = 0;
    unsigned long long analyzed = 0;

    /* 处理耗时统计：音频线程自己记，UI 线程只读 */
    unsigned long long blocks = 0;
    unsigned long long last_ns = 0;
    unsigned long long max_ns = 0;
    unsigned long long total_ns = 0;
    long long over_budget = 0;
    double budget_ns = 0.0;
};


namespace {

int round_pow2(int value) {
    int power = 1;
    if (value <= 1) return 1;
    while (power < value && power < (1 << 20)) power <<= 1;
    return power;
}

}  // namespace

extern "C" yieyu_session *yieyu_session_create(int sample_rate, int channels, int fft_size, int bin_count) {
    if (sample_rate <= 0 || channels <= 0 || bin_count <= 0) return nullptr;

    auto *session = new (std::nothrow) yieyu_session();
    if (session == nullptr) return nullptr;

    session->sample_rate = sample_rate;
    session->channels = channels;
    session->fft_size = round_pow2(fft_size > 0 ? fft_size : 1024);
    session->bin_count = bin_count;

    /* 鉴别器用固定 4096 点：约 10.8Hz/bin（44.1k），判 14.5k/16k/19.5k 三道坎够用。
     * 与频谱显示的 fft_size 无关 —— 视觉要快，判档要细，两件事别绑在一起。 */
    try {
        session->lossless = std::make_unique<yieyu::LosslessProbe>(sample_rate, channels, 4096);
    } catch (...) {
        session->lossless = nullptr;  /* 建不起来就当没有这个功能，绝不拖垮播放 */
    }

    /* 环形缓冲至少装得下两帧，否则 analyze 永远取不到完整窗口 */
    int capacity = YIEYU_SESSION_RING_CAPACITY;
    if (capacity < session->fft_size * 2) capacity = session->fft_size * 2;

    try {
        session->ring.assign(static_cast<size_t>(capacity), 0);
        session->fft_block.assign(static_cast<size_t>(session->fft_size), 0);
    } catch (...) {
        // 分配失败：RAII 会自动释放已分配的部分，只需把对象本身删掉
        delete session;
        return nullptr;
    }
    return session;
}

extern "C" void yieyu_session_destroy(yieyu_session *session) {
    if (session == nullptr) return;
    // 每个内核各自判空销毁。原来这段被 if (eq != nullptr) 整个罩住，
    // 结果是"没开过 EQ 的会话销毁时，味精/环绕/混响/卷积全都泄漏"。
    yieyu_vinyl_destroy(session->vinyl);
    yieyu_surround_destroy(session->surround);
    yieyu_reverb_destroy(session->reverb);
    yieyu_conv_destroy(session->conv);
    yieyu_hrtf_destroy(session->hrtf);
    yieyu_eq31_destroy(session->eq);
    session->vinyl = nullptr;
    session->hrtf = nullptr;

    session->surround = nullptr;
    session->reverb = nullptr;
    session->conv = nullptr;
    session->eq = nullptr;
    /* std::vector 在这里自己析构，不需要任何 free */
    delete session;
}


extern "C" void yieyu_process_block(yieyu_session *session,
                                    const int16_t *in, int sample_count,
                                    int16_t *out,
                                    float gain, int apply_gain,
                                    yieyu_block_stats *stats) {
    if (stats != nullptr) {
        stats->peak = 0.0f;
        stats->rms = 0.0f;
        stats->silent = 1;
        stats->samples = 0;
    }
    if (session == nullptr || in == nullptr || sample_count <= 0) return;

    /* 计时起点：整块处理（增益 + 味精 + EQ + 环形缓冲）都算进去 */
    struct timespec ts_start;
    clock_gettime(CLOCK_MONOTONIC, &ts_start);

    /* 1) 输出。
apply_gain = 0 时只有 memcpy —— 这条路径不可能把声音改坏。 */
    if (out != nullptr) {
        memcpy(out, in, static_cast<size_t>(sample_count) * sizeof(int16_t));
        if (apply_gain != 0) {
            const float safe_gain = gain > 0.0f ? gain : 0.0f;
            if (safe_gain > 1.0f) {
                yieyu_apply_gain_soft(out, sample_count, safe_gain);
            } else if (safe_gain < 1.0f) {
                yieyu_apply_gain(out, sample_count, safe_gain);
            }
        }
    }

    /* 1.4) 味精（黑胶/胆机）：放在 EQ 之前 —— 先"过一遍磁带"再由 EQ 塑形，
     *      与老项目的顺序一致（vinyl → eq）。关闭时完全旁路。 */
    if (out != nullptr && session->vinyl_enabled != 0 && session->vinyl != nullptr) {
        yieyu_vinyl_process_i16(session->vinyl, out, out, sample_count);
    }

    /* 1.5) 均衡器：只有启用时才动样本；关闭时上面的 memcpy 就是全部处理。 */
    if (out != nullptr && session->eq_enabled != 0 && session->eq != nullptr) {
        yieyu_eq31_process_i16(session->eq, out, out, sample_count);
    }

    /* 1.55) 混响：在环绕之前 —— 先把空间做出来，再动声像。
     *       关闭时完全不处理，逐字节直通。
     *       装了 IR 走卷积（真实房间），没装回退算法混响（不假装有 IR）。 */
    if (out != nullptr && session->reverb_preset != 0) {
        if (session->conv != nullptr && yieyu_conv_ready(session->conv) != 0) {
            yieyu_conv_process_i16(session->conv, out, out, sample_count);
            // 淡出完成：这时候才真正算"关掉"
            if (session->conv_fade != 0 && yieyu_conv_enabled(session->conv) == 0) {
                session->reverb_preset = 0;
                session->conv_fade = 0;
            }
        } else if (session->reverb != nullptr) {
            yieyu_reverb_process_i16(session->reverb, out, out, sample_count);
        }
    }


    /* 1.6) 环绕：放在最后（空间处理应在音色塑造之后），关掉即逐字节直通。 */

    // 条件只看"实例是否存在"：关闭后还要让权重衰减完（内核不 active 时自己直通）
    if (out != nullptr && session->surround != nullptr) {
        yieyu_surround_process_i16(session->surround, out, out, sample_count);
    }


    /* 1.7) 头追空间音频：整条链的最后一步，把立体声渲染成双耳。
     *      只在真的可用时处理；关掉即逐字节直通（零延迟）。 */
    if (out != nullptr && session->hrtf_enabled != 0 && session->hrtf != nullptr) {
        yieyu_hrtf_process_i16(session->hrtf, out, out, sample_count);
    }



    /* 1.9) 假无损鉴别器：喂的是**原始输入**（处理前），否则自己加的 EQ 会把结论带偏。
     *      只做下混 + 入队，FFT 由 UI 线程 poll 时做。 */
    if (session->lossless) {
        session->lossless->feed(in, sample_count, session->channels);
    }

    /* 2) 统计 + 环形缓冲（用原始输入：频谱显示的是"处理前"的声音）。音频线程上就这么多活儿。 */
    const int channels = session->channels > 0 ? session->channels : 1;
    const int frames = sample_count / channels;
    const int capacity = static_cast<int>(session->ring.size());
    if (capacity <= 0) return;

    long long peak = 0;
    double energy = 0.0;
    int nonzero = 0;
    int write = session->ring_write;

    for (int frame = 0; frame < frames; ++frame) {
        const int base = frame * channels;
        long mix = 0;
        for (int channel = 0; channel < channels; ++channel) {
            const int16_t value = in[base + channel];
            const long magnitude = value < 0 ? -static_cast<long>(value) : static_cast<long>(value);
            if (magnitude > peak) peak = magnitude;
            if (value != 0) nonzero = 1;
            mix += value;
        }
        mix /= channels;
        energy += static_cast<double>(mix) * static_cast<double>(mix);
        session->ring[static_cast<size_t>(write)] = static_cast<int16_t>(mix);
        if (++write >= capacity) write = 0;
    }

    session->ring_write = write;
    session->written += static_cast<unsigned long long>(frames);

    if (stats != nullptr) {
        stats->samples = sample_count;
        stats->peak = static_cast<float>(static_cast<double>(peak) / 32768.0);
        stats->rms = frames > 0
                     ? static_cast<float>(std::sqrt(energy / static_cast<double>(frames)) / 32768.0)
                     : 0.0f;
        stats->silent = nonzero != 0 ? 0 : 1;
    }

    /* ---- 耗时统计：只在尾部记一次，不干扰热路径 ---- */
    struct timespec ts_end;
    clock_gettime(CLOCK_MONOTONIC, &ts_end);
    const unsigned long long elapsed_ns =
        (unsigned long long) (ts_end.tv_sec - ts_start.tv_sec) * 1000000000ULL +
        (unsigned long long) (ts_end.tv_nsec - ts_start.tv_nsec);
    session->blocks += 1;
    session->last_ns = elapsed_ns;
    session->total_ns += elapsed_ns;
    if (elapsed_ns > session->max_ns) session->max_ns = elapsed_ns;
    /* 预算：这块音频本身的播放时长的一半。超过就该担心 underrun 了 */
    const double block_ns = session->sample_rate > 0
                            ? (double) frames * 1e9 / (double) session->sample_rate
                            : 0.0;
    session->budget_ns = block_ns * 0.5;
    if (block_ns > 0.0 && (double) elapsed_ns > session->budget_ns) {
        session->over_budget += 1;
    }
}

extern "C" void yieyu_session_get_timing(yieyu_session *session, yieyu_process_timing *out) {
    if (session == nullptr || out == nullptr) return;
    out->blocks = session->blocks;
    out->last_ns = session->last_ns;
    out->max_ns = session->max_ns;
    out->total_ns = session->total_ns;
    out->over_budget = session->over_budget;
    out->budget_ns = session->budget_ns;
}


extern "C" int yieyu_analyze_bins(yieyu_session *session, float *out_bins, int max_bins) {
    if (session == nullptr || out_bins == nullptr || max_bins <= 0) return 0;
    /* 没有新数据就别重复算：UI 每帧轮询也不会白烧 CPU */
    if (session->written == session->analyzed) return 0;

    const int need = session->fft_size;
    if (session->written < static_cast<unsigned long long>(need)) {
        session->analyzed = session->written;
        return 0;
    }

    const int capacity = static_cast<int>(session->ring.size());
    int start = session->ring_write - need;
    while (start < 0) start += capacity;

    for (int index = 0; index < need; ++index) {
        int at = start + index;
        if (at >= capacity) at -= capacity;
        session->fft_block[static_cast<size_t>(index)] = session->ring[static_cast<size_t>(at)];
    }
    session->analyzed = session->written;

    const int bins = max_bins < session->bin_count ? max_bins : session->bin_count;
    return yieyu_spectrum_pcm16(session->fft_block.data(), need, 1, need, out_bins, bins);
}

extern "C" void yieyu_session_set_eq(yieyu_session *session, int enabled, int bands,
                                     const float *gains_db, int count) {
    if (session == nullptr) return;

    if (enabled == 0) {
        session->eq_enabled = 0;   /* 关闭：不创建、不处理，逐字节透传 */
        return;
    }

    /* 首次启用才创建内核；之后复用（热路径不分配） */
    if (session->eq == nullptr) {
        session->eq = yieyu_eq31_create(session->sample_rate, session->channels);
        if (session->eq == nullptr) {
            session->eq_enabled = 0;
            return;
        }
    }

    session->eq_bands = bands > 0 ? bands : 31;
    for (int i = 0; i < 31; ++i) session->eq_gains[i] = 0.0f;
    if (gains_db != nullptr) {
        const int limit = count < 31 ? count : 31;
        for (int i = 0; i < limit; ++i) session->eq_gains[i] = gains_db[i];
    }
    yieyu_eq31_set_gains31(session->eq, session->eq_gains, 31);
    yieyu_eq31_set_bands(session->eq, session->eq_bands);
    yieyu_eq31_set_enabled(session->eq, 1);
    yieyu_eq31_set_headroom(session->eq, 1);
    session->eq_enabled = 1;
}

/**
 * 环绕：mode 0 = 关闭（不创建内核）。
 * 参数顺序与 Kotlin 层一致，避免两边各记一套。
 */
/**
 * 混响：preset 0 = 关闭（不创建内核）。
 * wet 单独给，因为不同房间的合适湿声不同，预设只是起点。
 */
extern "C" void yieyu_session_set_reverb(yieyu_session *session, int preset, float wet) {
    if (session == nullptr) return;

    if (preset <= 0) {
        /*
         * 关混响：不能直接把 reverb_preset 置 0 —— 那样这一块之后就不再调用卷积，
         * 湿声从满音量瞬间消失，就是一声"咔"。
         * 先让卷积内核把湿声淡到 0（30ms），淡完在 process 里真正收尾。
         */
        if (session->conv != nullptr && yieyu_conv_ready(session->conv) != 0) {
            yieyu_conv_set_enabled(session->conv, 0);
            session->conv_fade = 1;
        } else {
            session->reverb_preset = 0;
        }
        if (session->reverb != nullptr) yieyu_reverb_set_enabled(session->reverb, 0);
        return;
    }
    session->conv_fade = 0;

    if (session->reverb == nullptr) {
        session->reverb = yieyu_reverb_create(session->sample_rate, session->channels);
        if (session->reverb == nullptr) {
            session->reverb_preset = 0;
            return;
        }
    }

    yieyu_reverb_set_preset(session->reverb, preset);
    yieyu_reverb_set_wet(session->reverb, wet);
    yieyu_reverb_set_enabled(session->reverb, 1);
    session->reverb_preset = preset;
    session->reverb_wet = wet;

    // 有 IR 时让它接管（卷积优先），没有就继续用算法混响
    if (session->conv != nullptr) {
        yieyu_conv_set_wet(session->conv, wet);
        yieyu_conv_set_enabled(session->conv, 1);
    }

}

/**
 * 干/湿双音量（老项目的「原声音量 / 效果音量」）。
 * 只对卷积内核有意义；算法混响仍用自己的 wet 平滑。
 */
extern "C" void yieyu_session_set_reverb_mix(yieyu_session *session, float dry, float wet_gain) {
    if (session == nullptr) return;
    session->reverb_wet = wet_gain;
    if (session->conv != nullptr) yieyu_conv_set_mix(session->conv, dry, wet_gain);
}

/**
 * 装载脉冲响应（wav 字节）。成功返回 1，失败返回 0 —— 失败不是错误，
 * 只是"这台设备这轮没有真 IR"，混响继续走算法内核。
 */
extern "C" int yieyu_session_load_ir(yieyu_session *session, const unsigned char *bytes,
                                     int size) {
    if (session == nullptr || bytes == nullptr || size <= 0) return 0;

    if (session->conv == nullptr) {
        session->conv = yieyu_conv_create(session->sample_rate, session->channels);
        if (session->conv == nullptr) return 0;
    }
    const int ok = yieyu_conv_load_wav(session->conv, (const uint8_t *) bytes, size);
    if (ok == 0) {
        yieyu_conv_destroy(session->conv);
        session->conv = nullptr;
        return 0;
    }
    yieyu_conv_set_wet(session->conv, session->reverb_wet);
    yieyu_conv_set_enabled(session->conv, 1);
    return 1;
}

extern "C" int yieyu_session_ir_ready(yieyu_session *session) {
    if (session == nullptr || session->conv == nullptr) return 0;
    return yieyu_conv_ready(session->conv);
}

extern "C" int yieyu_session_set_hrtf(yieyu_session *session, int on) {
    if (session == nullptr) return 0;
    if (on == 0) {
        session->hrtf_enabled = 0;
        // 内核自己的开关也要关：只改会话标志的话，内核那一层仍是"开着但直通"，
        // 结果就是下面这个已经踩过的坑（见 hrtf_enabled = 1 处注释）。
        if (session->hrtf != nullptr) yieyu_hrtf_set_enabled(session->hrtf, 0);
        return 1;
    }

    if (session->channels != 2) return 0;   // 双耳渲染只有立体声有意义
    if (session->hrtf == nullptr) {
        session->hrtf = yieyu_hrtf_create(session->sample_rate, session->channels);
        if (session->hrtf == nullptr) {
            session->hrtf_enabled = 0;
            return 0;   // 没 SDK：如实返回不可用，绝不假装有效果
        }
    }
    // ⚠ 这里曾经只设会话标志、忘了调内核的 set_enabled，
    // 于是内核一直走"关=直通"分支：界面上开着、hrtfReady 也是 true，
    // 实际一个块都没渲染（仪器测试里 hrtfDebug 显示 1,0,0,0）。
    // 这就是"假的开着"——本次修掉，并加自检规则 30 防止再犯。
    yieyu_hrtf_set_enabled(session->hrtf, 1);
    session->hrtf_enabled = 1;
    return 1;
}


extern "C" void yieyu_session_set_hrtf_listener(yieyu_session *session, const float *values) {
    if (session == nullptr || session->hrtf == nullptr) return;
    yieyu_hrtf_set_listener(session->hrtf, values);
}

extern "C" int yieyu_session_hrtf_ready(yieyu_session *session) {
    if (session == nullptr || session->hrtf == nullptr) return 0;
    return yieyu_hrtf_ready(session->hrtf);
}

extern "C" void yieyu_session_hrtf_debug(yieyu_session *session, int *out, int count) {
    if (out == nullptr || count <= 0) return;
    if (session == nullptr || session->hrtf == nullptr) {
        for (int i = 0; i < count && i < 4; ++i) out[i] = 0;
        return;
    }
    yieyu_hrtf_debug(session->hrtf, out, count);
}

extern "C" void yieyu_session_conv_debug(yieyu_session *session, int *out, int count) {

    if (session == nullptr || out == nullptr || count <= 0) return;
    if (session->conv == nullptr) {
        for (int i = 0; i < count && i < 10; ++i) out[i] = 0;

        return;
    }

    yieyu_conv_debug(session->conv, out, count);
}


extern "C" int yieyu_session_reverb_preset(yieyu_session *session) {

    if (session == nullptr) return 0;
    return session->reverb_preset;
}

extern "C" void yieyu_session_set_surround(yieyu_session *session, int mode, float amount,

                                          float speed) {
    if (session == nullptr) return;

    if (mode <= 0) {
        session->surround_mode = 0;
        // 不能立刻停处理：权重还在，突然停会留下"半个效果"的爆音尾巴。
        // 让内核继续把权重衰减到 0（它自己判定 active()），之后自然逐字节直通。
        if (session->surround != nullptr) {
            yieyu_surround_set_mode(session->surround, 0);
            yieyu_surround_set_enabled(session->surround, 0);
        }
        return;
    }


    if (session->surround == nullptr) {
        session->surround = yieyu_surround_create(session->sample_rate, session->channels);
        if (session->surround == nullptr) {
            session->surround_mode = 0;
            return;
        }
    }

    yieyu_surround_set_mode(session->surround, mode);
    yieyu_surround_set_amount(session->surround, amount);
    yieyu_surround_set_speed(session->surround, speed);
    yieyu_surround_set_enabled(session->surround, 1);
    session->surround_mode = mode;
}

extern "C" void yieyu_session_set_vinyl(yieyu_session *session, int enabled, float amount,

                                      int tube, int noise, int wow, int lpf) {
    if (session == nullptr) return;

    if (enabled == 0) {
        session->vinyl_enabled = 0;   /* 关闭：不创建、不处理，逐字节透传 */
        return;
    }

    /* 首次启用才创建内核；之后复用（热路径不分配） */
    if (session->vinyl == nullptr) {
        session->vinyl = yieyu_vinyl_create(session->sample_rate, session->channels);
        if (session->vinyl == nullptr) {
            session->vinyl_enabled = 0;
            return;
        }
    }

    yieyu_vinyl_set_amount(session->vinyl, amount);
    yieyu_vinyl_set_tube(session->vinyl, tube);
    yieyu_vinyl_set_noise(session->vinyl, noise);
    yieyu_vinyl_set_wow(session->vinyl, wow);
    yieyu_vinyl_set_quality(session->vinyl, 1);
    yieyu_vinyl_set_lpf(session->vinyl, lpf);
    yieyu_vinyl_set_enabled(session->vinyl, 1);
    session->vinyl_enabled = 1;
}

extern "C" int yieyu_session_surround_mode(yieyu_session *session) {
    if (session == nullptr) return 0;
    return session->surround_mode;
}

extern "C" int yieyu_session_vinyl_enabled(yieyu_session *session) {

    return session != nullptr && session->vinyl_enabled != 0 ? 1 : 0;
}

extern "C" int yieyu_session_eq_enabled(yieyu_session *session) {
    return session != nullptr && session->eq_enabled != 0 ? 1 : 0;
}

extern "C" int yieyu_session_lossless_poll(yieyu_session *session, double *out, int capacity) {
    if (session == nullptr || out == nullptr || capacity < YIEYU_LOSSLESS_SLOTS) return 0;
    if (!session->lossless) return 0;
    /* 先补做最多 16 帧 FFT（约 1.5 秒音频），再取结论 —— 分析全在这一侧，音频线程不碰 */
    session->lossless->drain(16);
    const yieyu::LosslessReport report = session->lossless->report();
    out[0] = report.cutoff_hz;
    out[1] = report.level_db;
    out[2] = report.confidence;
    out[3] = static_cast<double>(report.verdict);
    out[4] = static_cast<double>(report.frames);
    out[5] = report.seconds;
    return YIEYU_LOSSLESS_SLOTS;
}

extern "C" void yieyu_session_lossless_reset(yieyu_session *session) {
    if (session != nullptr && session->lossless) session->lossless->reset();
}
