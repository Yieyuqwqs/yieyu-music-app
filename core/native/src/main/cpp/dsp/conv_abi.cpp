#include "conv_abi.h"

#include <cstring>
#include <new>
#include <vector>


#include "convolver.h"
#include "wav_reader.h"

struct yieyu_conv {
    yieyu::ConvolverCore core;
    float wet = 1.0f;
    /** 干声增益（默认随 wet 让位，见 set_mix） */
    float dry_gain = 1.0f;
    /** 湿声增益：老项目「效果音量」最大 240%，所以内部按 wet × 2.4 放大 */
    float wet_gain = 2.4f;
    /** 当前实际生效的湿声增益（渐变用） */
    float wet_now = 0.0f;
    /** 渐变起点与剩余样本数：换房间时不能让湿声瞬间跳上去（那是一声"咔"） */
    float ramp_from = 0.0f;
    int ramp_left = 0;
    int ramp_total = 1;
    int sample_rate = 44100;


    /** 原地处理时保存干声副本（避免把湿声当干声混，见 process_i16 注释） */
    std::vector<int16_t> dry_scratch;
};


extern "C" yieyu_conv *yieyu_conv_create(int sample_rate, int channels) {
    auto *wrapper = new (std::nothrow) yieyu_conv();
    if (wrapper == nullptr) return nullptr;
    if (!wrapper->core.configure(sample_rate, channels)) {
        delete wrapper;
        return nullptr;
    }
    wrapper->sample_rate = sample_rate > 0 ? sample_rate : 44100;
    wrapper->ramp_total = wrapper->sample_rate * 30 / 1000;   // 30ms 渐变
    if (wrapper->ramp_total < 1) wrapper->ramp_total = 1;
    return wrapper;
}

/** 从当前实际值开始，用 30ms 渐变到新的目标值（避免换房间时"咔"一声） */
static void start_wet_ramp(yieyu_conv *c) {
    c->ramp_from = c->wet_now;
    c->ramp_left = c->ramp_total;
}


extern "C" void yieyu_conv_destroy(yieyu_conv *c) { delete c; }

extern "C" int yieyu_conv_load_wav(yieyu_conv *c, const uint8_t *bytes, int size) {
    if (c == nullptr || bytes == nullptr || size <= 0) return 0;
    yieyu::WavData wav;
    if (!yieyu::parse_wav(bytes, size, &wav)) return 0;
    // 采样率不同的 IR 由内核重采样到会话率（老项目 WaveImpulse 同做法），
    // 不重采样的话 48k 的 IR 在 44.1k 会话里房间会小 8.8%、尾巴偏亮。
    if (!c->core.load_ir(wav.samples.data(), wav.frames, wav.channels, wav.sample_rate)) return 0;
    // 新房间的声音从 0 渐入 30ms：直接满湿声接上去会有一声爆点
    c->wet_now = 0.0f;
    c->ramp_from = 0.0f;
    c->ramp_left = c->ramp_total;
    return 1;
}


/**
 * 干/湿双音量（对应老项目的「原声音量 / 效果音量」）。
 * wet_gain 允许到 2.4：卷积混响按 -58dBFS 参考归一化后本身偏轻，
 * 不放大就"开了像没开"——这正是上一版听着没效果的原因之一。
 */
extern "C" void yieyu_conv_set_mix(yieyu_conv *c, float dry, float wet_gain) {
    if (c == nullptr) return;
    if (!(dry == dry)) dry = 1.0f;
    if (!(wet_gain == wet_gain)) wet_gain = 0.0f;
    c->dry_gain = dry < 0.0f ? 0.0f : (dry > 1.0f ? 1.0f : dry);
    c->wet_gain = wet_gain < 0.0f ? 0.0f : (wet_gain > 2.4f ? 2.4f : wet_gain);
    start_wet_ramp(c);
}



extern "C" int yieyu_conv_ready(yieyu_conv *c) {
    if (c == nullptr) return 0;
    return c->core.ready() ? 1 : 0;
}

extern "C" void yieyu_conv_set_wet(yieyu_conv *c, float wet) {
    if (c == nullptr) return;
    if (!(wet == wet)) wet = 0.0f;  // NaN
    const float clamped = wet < 0.0f ? 0.0f : (wet > 1.0f ? 1.0f : wet);
    c->wet = clamped;
    // 界面 0~100% 映射到老项目的「效果音量」0~240%：
    // 卷积核按 -58dBFS 归一化，只给 100% 会"开了像没开"。
    c->wet_gain = clamped * 2.4f;
    // 干声随湿声略微让位，避免加混响后整体变响（"听着吵"的常见原因）
    c->dry_gain = 1.0f - 0.35f * clamped;
    start_wet_ramp(c);
}



extern "C" void yieyu_conv_set_enabled(yieyu_conv *c, int on) {
    if (c != nullptr) c->core.set_enabled(on);
}

extern "C" void yieyu_conv_reset(yieyu_conv *c) {
    if (c != nullptr) c->core.reset();
}

extern "C" void yieyu_conv_debug(yieyu_conv *c, int *out, int count) {
    if (c == nullptr || out == nullptr || count <= 0) return;
    // [0..4] 状态；[5..7] 能量探针（IR 频域 / 输入频域 / 累加后频域），定标 1e6
    const int values[10] = {
        c->core.ready() ? 1 : 0,
        c->core.enabled() ? 1 : 0,
        c->core.partitions(),
        (int) (c->core.blocks_done() > 2147483647ULL ? 2147483647ULL : c->core.blocks_done()),
        c->core.last_peak(),
        c->core.probe_h(),
        c->core.probe_x(),
        c->core.probe_acc(),
        c->core.probe_in_first(),
        c->core.probe_frames(),
    };
    for (int i = 0; i < count && i < 10; ++i) out[i] = values[i];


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

    const int frames = c->core.process_i16(in, out, sample_count);
    if (!c->core.ready() || !c->core.enabled()) return frames;  // 直通路径：内核已 memcpy

    // 干湿混合：湿声来自卷积，干声取副本。
    // 两个增益都能被 yieyu_conv_set_mix 覆盖（界面的原声/效果双滑杆）。
    const float wet_target = c->wet_gain;
    const float dry = c->dry_gain;

    for (int i = 0; i < sample_count; ++i) {
        // 湿声增益按样本渐变（30ms）：换房间/拖推子时不会"咔"一声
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
    return frames;
}

