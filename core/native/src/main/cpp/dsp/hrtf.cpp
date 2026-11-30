// 头追空间音频：Steam Audio（Apache-2.0）一阶 Ambisonics + HRTF 解码。
// 结构与老项目 hrtf_jni.cpp 相同，只是把 JNI 剥掉、改成"攒够一块再渲染"的流式内核。
#include "hrtf.h"

#include <cmath>
#include <cstring>
#include <new>

#if YIEYU_HAVE_PHONON
#include "phonon.h"
#endif

namespace yieyu {
namespace {

inline float to_float(int16_t v) { return (float) v / 32768.0f; }

inline int16_t to_i16(float v) {
    if (!(v == v)) return 0;              // NaN
    if (v > 1.0f) v = 1.0f;               // 避免 HRTF 偶发尖峰直接爆音
    if (v < -1.0f) v = -1.0f;
    return (int16_t) lrintf(v * 32767.0f);
}

bool finite9(const float *v) {
    for (int i = 0; i < 9; ++i) {
        if (!(v[i] > -4.0f && v[i] < 4.0f)) return false;  // 同时挡掉 NaN
    }
    return true;
}

}  // namespace

struct HrtfCore::Impl {
#if YIEYU_HAVE_PHONON
    IPLContext context = nullptr;
    IPLHRTF hrtf = nullptr;
    IPLAmbisonicsEncodeEffect encode_left = nullptr;
    IPLAmbisonicsEncodeEffect encode_right = nullptr;
    IPLAmbisonicsRotationEffect rotation = nullptr;
    IPLAmbisonicsBinauralEffect binaural = nullptr;
    IPLAudioBuffer mono{};
    IPLAudioBuffer encoded{};
    IPLAudioBuffer world{};
    IPLAudioBuffer head{};
    IPLAudioBuffer out{};
    bool buffers = false;
#endif
};

HrtfCore::HrtfCore() : impl_(new (std::nothrow) Impl()) {}

HrtfCore::~HrtfCore() {
#if YIEYU_HAVE_PHONON
    if (impl_ != nullptr && impl_->context != nullptr) {
        // 释放顺序与创建相反：效果 → HRTF → 缓冲 → 上下文
        if (impl_->binaural != nullptr) iplAmbisonicsBinauralEffectRelease(&impl_->binaural);
        if (impl_->rotation != nullptr) iplAmbisonicsRotationEffectRelease(&impl_->rotation);
        if (impl_->encode_left != nullptr) iplAmbisonicsEncodeEffectRelease(&impl_->encode_left);
        if (impl_->encode_right != nullptr) iplAmbisonicsEncodeEffectRelease(&impl_->encode_right);
        if (impl_->hrtf != nullptr) iplHRTFRelease(&impl_->hrtf);
        if (impl_->buffers) {
            iplAudioBufferFree(impl_->context, &impl_->mono);
            iplAudioBufferFree(impl_->context, &impl_->encoded);
            iplAudioBufferFree(impl_->context, &impl_->world);
            iplAudioBufferFree(impl_->context, &impl_->head);
            iplAudioBufferFree(impl_->context, &impl_->out);
        }
        iplContextRelease(&impl_->context);
    }
#endif
    delete impl_;
}


bool HrtfCore::configure(int sample_rate, int channels) {
#if YIEYU_HAVE_PHONON
    if (impl_ == nullptr) return false;
    if (sample_rate < 8000 || sample_rate > 192000) return false;
    if (channels != 2) return false;       // 双耳渲染只有立体声有意义
    sample_rate_ = sample_rate;
    channels_ = channels;
    configured_ = false;
    ready_ = false;

    IPLContextSettings context_settings{};
    context_settings.version = STEAMAUDIO_VERSION;
    context_settings.simdLevel = IPL_SIMDLEVEL_NEON;
    if (iplContextCreate(&context_settings, &impl_->context) != IPL_STATUS_SUCCESS) return false;

    IPLAudioSettings audio_settings{sample_rate, kFrame};

    IPLHRTFSettings hrtf_settings{};
    hrtf_settings.type = IPL_HRTFTYPE_DEFAULT;
    hrtf_settings.volume = 1.0f;
    hrtf_settings.normType = IPL_HRTFNORMTYPE_RMS;
    if (iplHRTFCreate(impl_->context, &audio_settings, &hrtf_settings, &impl_->hrtf) != IPL_STATUS_SUCCESS) {
        return false;
    }

    IPLAmbisonicsEncodeEffectSettings encode_settings{};
    encode_settings.maxOrder = 1;
    if (iplAmbisonicsEncodeEffectCreate(impl_->context, &audio_settings, &encode_settings, &impl_->encode_left) != IPL_STATUS_SUCCESS ||
        iplAmbisonicsEncodeEffectCreate(impl_->context, &audio_settings, &encode_settings, &impl_->encode_right) != IPL_STATUS_SUCCESS) {
        return false;
    }

    IPLAmbisonicsRotationEffectSettings rotation_settings{};
    rotation_settings.maxOrder = 1;
    if (iplAmbisonicsRotationEffectCreate(impl_->context, &audio_settings, &rotation_settings, &impl_->rotation) != IPL_STATUS_SUCCESS) {
        return false;
    }

    IPLAmbisonicsBinauralEffectSettings binaural_settings{};
    binaural_settings.hrtf = impl_->hrtf;
    binaural_settings.maxOrder = 1;
    if (iplAmbisonicsBinauralEffectCreate(impl_->context, &audio_settings, &binaural_settings, &impl_->binaural) != IPL_STATUS_SUCCESS) {
        return false;
    }

    if (iplAudioBufferAllocate(impl_->context, 1, kFrame, &impl_->mono) != IPL_STATUS_SUCCESS) return false;
    if (iplAudioBufferAllocate(impl_->context, 4, kFrame, &impl_->encoded) != IPL_STATUS_SUCCESS) return false;
    if (iplAudioBufferAllocate(impl_->context, 4, kFrame, &impl_->world) != IPL_STATUS_SUCCESS) return false;
    if (iplAudioBufferAllocate(impl_->context, 4, kFrame, &impl_->head) != IPL_STATUS_SUCCESS) return false;
    if (iplAudioBufferAllocate(impl_->context, 2, kFrame, &impl_->out) != IPL_STATUS_SUCCESS) return false;
    impl_->buffers = true;

    reset();
    configured_ = true;
    ready_ = true;
    return true;
#else
    (void) sample_rate;
    (void) channels;
    return false;   // 没有 SDK 就明确不可用，绝不假装有 HRTF
#endif
}

void HrtfCore::reset() {
    std::memset(in0_, 0, sizeof(in0_));
    std::memset(in1_, 0, sizeof(in1_));
    std::memset(out0_, 0, sizeof(out0_));
    std::memset(out1_, 0, sizeof(out1_));
    pos_ = 0;
    last_diff_ = 0;
    blocks_done_ = 0;
    sanitized_ = 0;
}

void HrtfCore::set_listener(const float values[9]) {
    if (values == nullptr) return;
    if (!finite9(values)) return;   // 姿态坏了宁可不更新，也不能把声场甩飞
    for (int i = 0; i < 9; ++i) listener_[i] = values[i];
}

void HrtfCore::render_chunk() {
#if YIEYU_HAVE_PHONON
    if (!ready_ || impl_ == nullptr) return;

    // 清空累加缓冲（世界坐标系下的声场）
    for (int ch = 0; ch < 4; ++ch) {
        std::memset(impl_->world.data[ch], 0, (size_t) kFrame * sizeof(float));
    }

    // 两只虚拟音箱：±30°（左 -30°，右 +30°，朝前为 -Z）
    const IPLVector3 dirs[2] = {{-0.5f, 0.0f, -0.8660254f}, {0.5f, 0.0f, -0.8660254f}};
    const float *sources[2] = {in0_, in1_};
    IPLAmbisonicsEncodeEffect effects[2] = {impl_->encode_left, impl_->encode_right};

    for (int s = 0; s < 2; ++s) {
        std::memcpy(impl_->mono.data[0], sources[s], (size_t) kFrame * sizeof(float));
        IPLAmbisonicsEncodeEffectParams params{};
        params.order = 1;
        params.direction = dirs[s];
        iplAmbisonicsEncodeEffectApply(effects[s], &params, &impl_->mono, &impl_->encoded);
        for (int ch = 0; ch < 4; ++ch) {
            float *dst = impl_->world.data[ch];
            const float *src = impl_->encoded.data[ch];
            for (int i = 0; i < kFrame; ++i) dst[i] += src[i];
        }
    }

    // 按头部朝向旋转声场
    IPLAmbisonicsRotationEffectParams rotation_params{};
    rotation_params.orientation.right = IPLVector3{listener_[0], listener_[1], listener_[2]};
    rotation_params.orientation.up = IPLVector3{listener_[3], listener_[4], listener_[5]};
    rotation_params.orientation.ahead = IPLVector3{listener_[6], listener_[7], listener_[8]};
    rotation_params.orientation.origin = IPLVector3{0.0f, 0.0f, 0.0f};
    rotation_params.order = 1;
    iplAmbisonicsRotationEffectApply(impl_->rotation, &rotation_params, &impl_->world, &impl_->head);

    // HRTF 解码成双耳
    IPLAmbisonicsBinauralEffectParams binaural_params{};
    binaural_params.hrtf = impl_->hrtf;
    binaural_params.order = 1;
    iplAmbisonicsBinauralEffectApply(impl_->binaural, &binaural_params, &impl_->head, &impl_->out);

    int diff = 0;
    for (int i = 0; i < kFrame; ++i) {
        float l = impl_->out.data[0][i];
        float r = impl_->out.data[1][i];
        // HRTF 偶发的非有限值会让整块变噪声：清零并计数（诊断能看见）
        if (!(l > -8.0f && l < 8.0f)) {
            l = 0.0f;
            ++sanitized_;
        }
        if (!(r > -8.0f && r < 8.0f)) {
            r = 0.0f;
            ++sanitized_;
        }
        out0_[i] = l;
        out1_[i] = r;
        const int d = (int) (std::fabs(l - r) * 32767.0f);
        if (d > diff) diff = d;
    }
    last_diff_ = diff;
    ++blocks_done_;
#endif
}

int HrtfCore::process_i16(const int16_t *in, int16_t *out, int sample_count) {
    if (in == nullptr || out == nullptr || sample_count <= 0) return 0;
    const int frames = sample_count / 2;
    if (!ready_ || !enabled_ || channels_ != 2) {
        std::memcpy(out, in, (size_t) sample_count * sizeof(int16_t));  // 关 = 直通，零延迟
        return frames;
    }

    for (int f = 0; f < frames; ++f) {
        const int16_t l = to_i16(out0_[pos_]);
        const int16_t r = to_i16(out1_[pos_]);
        in0_[pos_] = to_float(in[f * 2]);
        in1_[pos_] = to_float(in[f * 2 + 1]);
        out[f * 2] = l;
        out[f * 2 + 1] = r;
        ++pos_;
        if (pos_ >= kFrame) {
            pos_ = 0;
            render_chunk();
        }
    }
    return frames;
}

}  // namespace yieyu
