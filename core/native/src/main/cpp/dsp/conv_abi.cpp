#include "conv_abi.h"

#include <cmath>
#include <cstring>
#include <new>
#include <utility>
#include <vector>

#include "convolver.h"
#include "wav_reader.h"

/**
 * 双卷积器（A/B）交叉淡化。
 *
 * 为什么需要两个：
 * 换房间时如果直接 reset 旧卷积器，旧房间的尾巴会从满音量**瞬间归零**——
 * 听感就是一声"咔"，房间越湿越大声越明显（用户原话："来回切换它是有噪音的"）。
 * 现在换房间走这条路：
 *   1. 新 IR 装进**另一个**内核（旧内核继续正常出声，音频线程不停、不出干声空洞）
 *   2. 音频线程同时跑两个内核，把两路湿声按 150ms 余弦交叉淡化
 *   3. 淡化结束后旧的才清空，角色互换
 *
 * 代价：淡化期间两个内核的 kernel/history 同时在内存里（约 2×IR 长度），
 * 换完这个代价就消失。换来的是切换时零咔哒、零空洞。
 */
struct yieyu_conv {
    /** 两个内核：active 正在出声，idle 是空位（或正在交叉淡化的新房间） */
    yieyu::ConvolverCore cores[2];
    int active = 0;

    float wet = 1.0f;
    /** 干声增益（默认随 wet 让位，见 set_mix） */
    float dry_gain = 1.0f;
    /** 湿声增益：老项目「效果音量」最大 240%，所以内部按 wet × 2.4 放大 */
    float wet_gain = 2.4f;
    /** 当前实际生效的湿声增益（渐变用） */
    float wet_now = 0.0f;
    /** 渐变起点与剩余样本数：拖推子时不能让湿声瞬间跳上去（那是一声"咔"） */
    float ramp_from = 0.0f;
    int ramp_left = 0;
    int ramp_total = 1;
    int sample_rate = 44100;

    /** 交叉淡化进度：-1 = 没在淡化；0..total = 进行中 */
    int fade_pos = -1;
    int fade_total = 1;
    /** 是否已经装过 IR（第一次装载要渐变淡入，避免冷启动爆点） */
    bool ever_loaded = false;
    /** 1 = 正在"淡到 0 再关"（关混响不能硬切，那是一声咔） */
    int pending_disable = 0;

    /** 原地处理时保存干声副本（避免把湿声当干声混，见 process_i16 注释） */
    std::vector<int16_t> dry_scratch;
    /** 交叉淡化时新内核的临时湿声缓冲 */
    std::vector<int16_t> wet_scratch;

    yieyu::ConvolverCore &cur() { return cores[active]; }
    yieyu::ConvolverCore &spare() { return cores[active ^ 1]; }
};

extern "C" yieyu_conv *yieyu_conv_create(int sample_rate, int channels) {
    auto *wrapper = new (std::nothrow) yieyu_conv();
    if (wrapper == nullptr) return nullptr;
    for (auto &core : wrapper->cores) {
        if (!core.configure(sample_rate, channels)) {
            delete wrapper;
            return nullptr;
        }
    }
    wrapper->sample_rate = sample_rate > 0 ? sample_rate : 44100;
    wrapper->ramp_total = wrapper->sample_rate * 30 / 1000;   // 30ms 渐变
    if (wrapper->ramp_total < 1) wrapper->ramp_total = 1;
    // 交叉淡化 150ms：够长到听不出接缝，够短到换房间"跟手"
    wrapper->fade_total = wrapper->sample_rate * 150 / 1000;
    if (wrapper->fade_total < 2) wrapper->fade_total = 2;
    return wrapper;
}

/** 从当前实际值开始，用 30ms 渐变到新的目标值（避免拖推子时"咔"一声） */
static void start_wet_ramp(yieyu_conv *c) {
    c->ramp_from = c->wet_now;
    c->ramp_left = c->ramp_total;
}

extern "C" void yieyu_conv_destroy(yieyu_conv *c) { delete c; }

extern "C" int yieyu_conv_load_wav(yieyu_conv *c, const uint8_t *bytes, int size) {
    if (c == nullptr || bytes == nullptr || size <= 0) return 0;
    /*
     * 上一次交叉淡化还没淡完就又换房间：先把那次切换落定（角色互换 + 清空旧内核），
     * 再往空位里装新的。宁可这一次少 50ms 尾巴，也不能让音频线程读到正在被
     * 重写的 kernel（那是爆音和崩溃的来源）。
     */
    if (c->fade_pos >= 0) {
        c->active ^= 1;
        c->cores[c->active ^ 1].reset();
        c->fade_pos = -1;
    }

    yieyu::WavData wav;
    if (!yieyu::parse_wav(bytes, size, &wav)) return 0;

    /*
     * 新房间装进"空位"内核，**不碰**正在出声的那个：
     * 装填在调用线程（ExoPlayer/JNI 线程）完成，音频线程照常跑旧内核，
     * 所以换房间期间既没有干声空洞，也没有半成品状态。
     */
    auto &target = c->spare();
    if (!target.load_ir(wav.samples.data(), wav.frames, wav.channels, wav.sample_rate)) return 0;
    target.set_enabled(c->cur().enabled() || c->wet > 0.0001f ? 1 : 0);

    if (!c->ever_loaded || !c->cur().ready()) {
        // 第一次装载（或者之前一直是干的）：直接切过去，用 30ms 淡入，
        // 没有旧尾巴可交叉，硬接会有冷启动爆点。
        c->active ^= 1;
        c->ever_loaded = true;
        c->wet_now = 0.0f;
        c->ramp_from = 0.0f;
        c->ramp_left = c->ramp_total;
        c->fade_pos = -1;
        return 1;
    }

    // 有旧房间在出声：从这块开始交叉淡化，旧的尾巴自然淡出而不是被切断
    c->fade_pos = 0;
    return 1;
}

extern "C" int yieyu_conv_ready(yieyu_conv *c) {
    if (c == nullptr) return 0;
    return c->cur().ready() ? 1 : 0;
}

extern "C" int yieyu_conv_enabled(yieyu_conv *c) {
    if (c == nullptr) return 0;
    if (c->pending_disable != 0) return 1;   // 还在淡出，算"没关完"
    return (c->cores[0].enabled() || c->cores[1].enabled()) ? 1 : 0;
}

extern "C" void yieyu_conv_set_wet(yieyu_conv *c, float wet) {
    if (c == nullptr) return;
    if (!(wet == wet)) wet = 0.0f;  // NaN
    const float clamped = wet < 0.0f ? 0.0f : (wet > 1.0f ? 1.0f : wet);
    c->wet = clamped;
    if (clamped > 0.0f) c->pending_disable = 0;
    // 界面 0~100% 映射到老项目的「效果音量」0~240%：
    // 卷积核按 -58dBFS 归一化，只给 100% 会"开了像没开"。
    c->wet_gain = clamped * 2.4f;
    // 干声随湿声略微让位，避免加混响后整体变响（"听着吵"的常见原因）
    c->dry_gain = 1.0f - 0.35f * clamped;
    start_wet_ramp(c);
}

extern "C" void yieyu_conv_set_mix(yieyu_conv *c, float dry, float wet_gain) {
    if (c == nullptr) return;
    if (!(dry == dry)) dry = 1.0f;
    if (!(wet_gain == wet_gain)) wet_gain = 0.0f;
    /* 老项目每间房自己配 mainGain / sendGain（最高原声 1.8、效果 3.0），
     * 所以这里的上限要跟着放宽，否则"照搬那张表"会被静默夹掉一半。 */
    c->dry_gain = dry < 0.0f ? 0.0f : (dry > 2.0f ? 2.0f : dry);
    c->wet_gain = wet_gain < 0.0f ? 0.0f : (wet_gain > 3.0f ? 3.0f : wet_gain);
    if (c->wet_gain > 0.0f) c->pending_disable = 0;
    start_wet_ramp(c);
}

extern "C" void yieyu_conv_set_enabled(yieyu_conv *c, int on) {
    if (c == nullptr) return;
    if (on != 0) {
        /*
         * 开：内核恢复处理。
         * 只有"从关到开"才把湿声归零再淡入 30ms；
         * 本来就是开的（比如换房间时上层顺手 set_enabled(1)）不能归零，
         * 否则每次换房间都会先掉一次音量——那是另一种"咔"。
         */
        const bool was_on = (c->cores[0].enabled() || c->cores[1].enabled()) != 0;
        c->cores[0].set_enabled(1);
        c->cores[1].set_enabled(1);
        c->pending_disable = 0;
        if (!was_on) {
            c->wet_now = 0.0f;
            c->ramp_from = 0.0f;
            c->ramp_left = c->ramp_total;
        }
        return;
    }
    /*
     * 关：**不能**直接 set_enabled(0)——那是把湿声从满音量一刀切断，
     * 混响越大声"咔"越明显。先把湿声淡到 0，淡完在 process 里真正关掉。
     */
    if (c->cores[0].enabled() || c->cores[1].enabled()) {
        c->pending_disable = 1;
        c->ramp_from = c->wet_now;
        c->ramp_left = c->ramp_total;
    }
}

extern "C" void yieyu_conv_reset(yieyu_conv *c) {
    if (c == nullptr) return;
    c->cores[0].reset();
    c->cores[1].reset();
    c->fade_pos = -1;
}

extern "C" void yieyu_conv_debug(yieyu_conv *c, int *out, int count) {
    if (c == nullptr || out == nullptr || count <= 0) return;
    // [0..4] 状态；[5..7] 能量探针（IR 频域 / 输入频域 / 累加后频域），定标 1e6
    auto &core = c->cur();
    const int values[10] = {
        core.ready() ? 1 : 0,
        core.enabled() ? 1 : 0,
        core.partitions(),
        (int) (core.blocks_done() > 2147483647ULL ? 2147483647ULL : core.blocks_done()),
        core.last_peak(),
        core.probe_h(),
        core.probe_x(),
        core.probe_acc(),
        core.probe_in_first(),
        core.probe_frames(),
    };
    for (int i = 0; i < count && i < 10; ++i) out[i] = values[i];
}

/** 余弦交叉淡化曲线：两端斜率为 0，接缝处不会有"折角"（折角听起来就是咔） */
static inline float fade_shape(float t) {
    if (t <= 0.0f) return 0.0f;
    if (t >= 1.0f) return 1.0f;
    return 0.5f - 0.5f * std::cos(3.14159265358979f * t);
}

extern "C" int yieyu_conv_process_i16(yieyu_conv *c, const int16_t *in, int16_t *out,
                                      int sample_count) {
    if (c == nullptr || in == nullptr || out == nullptr || sample_count <= 0) return 0;

    /*
     * 会话是原地处理的（in == out），而内核会把 out 覆盖成湿声。
     * 所以这里必须先留一份干声副本，否则"干声"读到的其实是湿声——
     * 症状是干湿比例完全错、人声被混响顶掉。
     */
    const int16_t *dry_source = in;
    if (in == out) {
        try {
            if ((int) c->dry_scratch.size() < sample_count) {
                c->dry_scratch.resize((size_t) sample_count);
            }
        } catch (...) {
            return 0;
        }
        std::memcpy(c->dry_scratch.data(), in, (size_t) sample_count * sizeof(int16_t));
        dry_source = c->dry_scratch.data();
    }

    auto &core = c->cur();
    const int frames = core.process_i16(in, out, sample_count);
    if (!core.ready() || !core.enabled()) return frames;  // 直通路径：内核已 memcpy

    const bool crossfading = c->fade_pos >= 0 && c->spare().ready();
    if (crossfading) {
        try {
            if ((int) c->wet_scratch.size() < sample_count) {
                c->wet_scratch.resize((size_t) sample_count);
            }
        } catch (...) {
            c->fade_pos = -1;   // 内存不够就放弃交叉，退回直接切换（比崩溃好）
        }
    }

    if (crossfading && (int) c->wet_scratch.size() >= sample_count) {
        auto &next = c->spare();
        /*
         * 喂给新内核的必须是**干声原文**：会话是原地处理的（in == out），
         * 上面旧内核已经把 out 写成了湿声，此时 in 里已经不是干声了。
         */
        next.process_i16(dry_source, c->wet_scratch.data(), sample_count);

        const float wet_target_x = c->pending_disable != 0 ? 0.0f : c->wet_gain;
        for (int i = 0; i < sample_count; ++i) {
            float wet = wet_target_x;
            if (c->ramp_left > 0) {
                --c->ramp_left;
                const float t = 1.0f - (float) c->ramp_left / (float) c->ramp_total;
                wet = c->ramp_from + (wet_target_x - c->ramp_from) * t;
            }
            c->wet_now = wet;

            // 交叉淡化进度按样本推进：旧房间听起来是"淡出到空气里"，不是被掐断
            float k = 1.0f;
            if (c->fade_pos >= 0) {
                k = fade_shape((float) c->fade_pos / (float) c->fade_total);
                ++c->fade_pos;
                if (c->fade_pos > c->fade_total) c->fade_pos = c->fade_total;
            }
            const float wet_mix = (float) out[i] * (1.0f - k) + (float) c->wet_scratch[i] * k;
            const float mixed = (float) dry_source[i] * c->dry_gain + wet_mix * wet;
            if (!(mixed == mixed)) {
                out[i] = 0;
            } else if (mixed > 32767.0f) {
                out[i] = 32767;
            } else if (mixed < -32768.0f) {
                out[i] = -32768;
            } else {
                out[i] = (int16_t) mixed;
            }
        }
        if (c->pending_disable != 0 && c->ramp_left == 0 && c->wet_now <= 0.001f) {
            c->cores[0].set_enabled(0);
            c->cores[1].set_enabled(0);
            c->pending_disable = 0;
        }
        // 淡到头：角色互换，旧内核清空（它的尾巴已经淡到 0，现在清才不会有声）
        if (c->fade_pos >= c->fade_total) {
            c->active ^= 1;
            c->cores[c->active ^ 1].reset();
            c->fade_pos = -1;
        }
        return frames;
    }

    // 干湿混合：湿声来自卷积，干声取副本。
    // 两个增益都能被 yieyu_conv_set_mix 覆盖（界面的原声/效果双滑杆）。
    const float wet_target = c->pending_disable != 0 ? 0.0f : c->wet_gain;
    const float dry = c->dry_gain;

    for (int i = 0; i < sample_count; ++i) {
        // 湿声增益按样本渐变（30ms）：拖推子时不会"咔"一声
        float wet = wet_target;
        if (c->ramp_left > 0) {
            --c->ramp_left;
            const float t = 1.0f - (float) c->ramp_left / (float) c->ramp_total;
            wet = c->ramp_from + (wet_target - c->ramp_from) * t;
        }
        c->wet_now = wet;
        const float mixed = (float) dry_source[i] * dry + (float) out[i] * wet;

        if (!(mixed == mixed)) {
            out[i] = 0;
        } else if (mixed > 32767.0f) {
            out[i] = 32767;
        } else if (mixed < -32768.0f) {
            out[i] = -32768;
        } else {
            out[i] = (int16_t) mixed;
        }
    }
    if (c->pending_disable != 0 && c->ramp_left == 0 && c->wet_now <= 0.001f) {
        c->cores[0].set_enabled(0);
        c->cores[1].set_enabled(0);
        c->pending_disable = 0;
    }
    return frames;
}
