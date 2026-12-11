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
    // 逐个记录已分配的缓冲：中途失败也能逐项释放，不泄漏
    bool mono_alloc = false;
    bool encoded_alloc = false;
    bool world_alloc = false;
    bool head_alloc = false;
    bool out_alloc = false;
#endif
};

/** 逐项释放 Impl 持有的 SDK 对象（顺序与创建相反）；nullptr 安全 */
void HrtfCore::release_impl(Impl *impl) {
#if YIEYU_HAVE_PHONON
    if (impl == nullptr) return;
    if (impl->binaural != nullptr) iplAmbisonicsBinauralEffectRelease(&impl->binaural);
    if (impl->rotation != nullptr) iplAmbisonicsRotationEffectRelease(&impl->rotation);
    if (impl->encode_left != nullptr) iplAmbisonicsEncodeEffectRelease(&impl->encode_left);
    if (impl->encode_right != nullptr) iplAmbisonicsEncodeEffectRelease(&impl->encode_right);
    if (impl->hrtf != nullptr) iplHRTFRelease(&impl->hrtf);
    if (impl->context != nullptr) {
        if (impl->mono_alloc) iplAudioBufferFree(impl->context, &impl->mono);
        if (impl->encoded_alloc) iplAudioBufferFree(impl->context, &impl->encoded);
        if (impl->world_alloc) iplAudioBufferFree(impl->context, &impl->world);
        if (impl->head_alloc) iplAudioBufferFree(impl->context, &impl->head);
        if (impl->out_alloc) iplAudioBufferFree(impl->context, &impl->out);
        iplContextRelease(&impl->context);
    }
#else
    (void) impl;
#endif
}

HrtfCore::HrtfCore() : impl_(new (std::nothrow) Impl()) {
    const float identity[9] = {1, 0, 0, 0, 1, 0, 0, 0, -1};
    for (int i = 0; i < 9; ++i) listener_atomic_[i].store(identity[i], std::memory_order_relaxed);
}

HrtfCore::~HrtfCore() {
    release_impl(impl_);
    delete impl_;
}


bool HrtfCore::configure(int sample_rate, int channels) {
#if YIEYU_HAVE_PHONON
    if (sample_rate < 8000 || sample_rate > 192000) return false;
    if (channels != 2) return false;       // 双耳渲染只有立体声有意义
    // 在本地新 Impl 上完整建好再交换：中途失败逐项释放、旧配置原样保留；
    // 重复 configure 不再覆盖指针泄漏旧对象。
    // 前提：configure 不与 process 并发（set_enabled/set_listener/reset 可并发）。
    Impl *next = new (std::nothrow) Impl();
    if (next == nullptr) return false;
    const auto fail = [next]() {
        release_impl(next);
        delete next;
        return false;
    };

    IPLContextSettings context_settings{};
    context_settings.version = STEAMAUDIO_VERSION;
    // 按 ABI 选 SIMD：NEON 只在 ARM 上合法，x86_64 用 SSE2 基线
#if defined(__aarch64__) || defined(__arm__)
    context_settings.simdLevel = IPL_SIMDLEVEL_NEON;
#else
    context_settings.simdLevel = IPL_SIMDLEVEL_SSE2;
#endif
    if (iplContextCreate(&context_settings, &next->context) != IPL_STATUS_SUCCESS) return fail();

    IPLAudioSettings audio_settings{sample_rate, kFrame};

    IPLHRTFSettings hrtf_settings{};
    hrtf_settings.type = IPL_HRTFTYPE_DEFAULT;
    hrtf_settings.volume = 1.0f;
    hrtf_settings.normType = IPL_HRTFNORMTYPE_RMS;
    if (iplHRTFCreate(next->context, &audio_settings, &hrtf_settings, &next->hrtf) != IPL_STATUS_SUCCESS) {
        return fail();
    }

    IPLAmbisonicsEncodeEffectSettings encode_settings{};
    encode_settings.maxOrder = 1;
    if (iplAmbisonicsEncodeEffectCreate(next->context, &audio_settings, &encode_settings, &next->encode_left) != IPL_STATUS_SUCCESS ||
        iplAmbisonicsEncodeEffectCreate(next->context, &audio_settings, &encode_settings, &next->encode_right) != IPL_STATUS_SUCCESS) {
        return fail();
    }

    IPLAmbisonicsRotationEffectSettings rotation_settings{};
    rotation_settings.maxOrder = 1;
    if (iplAmbisonicsRotationEffectCreate(next->context, &audio_settings, &rotation_settings, &next->rotation) != IPL_STATUS_SUCCESS) {
        return fail();
    }

    IPLAmbisonicsBinauralEffectSettings binaural_settings{};
    binaural_settings.hrtf = next->hrtf;
    binaural_settings.maxOrder = 1;
    if (iplAmbisonicsBinauralEffectCreate(next->context, &audio_settings, &binaural_settings, &next->binaural) != IPL_STATUS_SUCCESS) {
        return fail();
    }

    if (iplAudioBufferAllocate(next->context, 1, kFrame, &next->mono) != IPL_STATUS_SUCCESS) return fail();
    next->mono_alloc = true;
    if (iplAudioBufferAllocate(next->context, 4, kFrame, &next->encoded) != IPL_STATUS_SUCCESS) return fail();
    next->encoded_alloc = true;
    if (iplAudioBufferAllocate(next->context, 4, kFrame, &next->world) != IPL_STATUS_SUCCESS) return fail();
    next->world_alloc = true;
    if (iplAudioBufferAllocate(next->context, 4, kFrame, &next->head) != IPL_STATUS_SUCCESS) return fail();
    next->head_alloc = true;
    if (iplAudioBufferAllocate(next->context, 2, kFrame, &next->out) != IPL_STATUS_SUCCESS) return fail();
    next->out_alloc = true;

    release_impl(impl_);
    delete impl_;
    impl_ = next;
    sample_rate_ = sample_rate;
    channels_ = channels;
    clear_buffers();
    configured_ = true;
    ready_.store(true, std::memory_order_release);
    return true;
#else
    (void) sample_rate;
    (void) channels;
    return false;   // 没有 SDK 就明确不可用，绝不假装有 HRTF
#endif
}

void HrtfCore::clear_buffers() {
    std::memset(in0_, 0, sizeof(in0_));
    std::memset(in1_, 0, sizeof(in1_));
    std::memset(out0_, 0, sizeof(out0_));
    std::memset(out1_, 0, sizeof(out1_));
    pos_ = 0;
}

/** 任意线程可调：清缓冲与 SDK 状态重置都推迟到音频线程下一块执行 */
void HrtfCore::reset() {
    clear_pending_.store(true, std::memory_order_release);
    sdk_reset_pending_.store(true, std::memory_order_release);
    last_diff_.store(0, std::memory_order_relaxed);
    blocks_done_.store(0, std::memory_order_relaxed);
    sanitized_.store(0, std::memory_order_relaxed);
}

void HrtfCore::set_listener(const float values[9]) {
    if (values == nullptr) return;
    if (!finite9(values)) return;   // 姿态坏了宁可不更新，也不能把声场甩飞
    // 序号锁写：奇数=写中，偶数=稳定；渲染线程读到奇数/变化就重试
    listener_seq_.fetch_add(1, std::memory_order_acq_rel);
    for (int i = 0; i < 9; ++i) listener_atomic_[i].store(values[i], std::memory_order_relaxed);
    listener_seq_.fetch_add(1, std::memory_order_release);
}

const float *HrtfCore::listener() const {
    for (int i = 0; i < 9; ++i) {
        listener_snapshot_[i] = listener_atomic_[i].load(std::memory_order_relaxed);
    }
    return listener_snapshot_;
}

void HrtfCore::render_chunk() {
#if YIEYU_HAVE_PHONON
    if (!ready() || impl_ == nullptr) return;
    if (sdk_reset_pending_.exchange(false, std::memory_order_acq_rel)) {
        // 重置 SDK 内部状态（卷积尾巴等），不只是清本地缓冲
        iplAmbisonicsEncodeEffectReset(impl_->encode_left);
        iplAmbisonicsEncodeEffectReset(impl_->encode_right);
        iplAmbisonicsRotationEffectReset(impl_->rotation);
        iplAmbisonicsBinauralEffectReset(impl_->binaural);
    }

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
    float pose[9];
    for (;;) {  // 序号锁读：9 个数必来自同一次 set_listener
        const unsigned long long seq = listener_seq_.load(std::memory_order_acquire);
        if ((seq & 1ULL) != 0) continue;
        for (int i = 0; i < 9; ++i) pose[i] = listener_atomic_[i].load(std::memory_order_relaxed);
        if (listener_seq_.load(std::memory_order_acquire) == seq) break;
    }
    IPLAmbisonicsRotationEffectParams rotation_params{};
    rotation_params.orientation.right = IPLVector3{pose[0], pose[1], pose[2]};
    rotation_params.orientation.up = IPLVector3{pose[3], pose[4], pose[5]};
    rotation_params.orientation.ahead = IPLVector3{pose[6], pose[7], pose[8]};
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
            sanitized_.fetch_add(1, std::memory_order_relaxed);
        }
        if (!(r > -8.0f && r < 8.0f)) {
            r = 0.0f;
            sanitized_.fetch_add(1, std::memory_order_relaxed);
        }
        out0_[i] = l;
        out1_[i] = r;
        const int d = (int) (std::fabs(l - r) * 32767.0f);
        if (d > diff) diff = d;
    }
    last_diff_.store(diff, std::memory_order_relaxed);
    blocks_done_.fetch_add(1, std::memory_order_relaxed);
#endif
}

int HrtfCore::process_i16(const int16_t *in, int16_t *out, int sample_count) {
    if (in == nullptr || out == nullptr || sample_count <= 0) return 0;
    const int frames = sample_count / 2;
    if (clear_pending_.exchange(false, std::memory_order_acq_rel)) clear_buffers();
    if (!ready() || !enabled() || channels_ != 2) {
        std::memmove(out, in, (size_t) sample_count * sizeof(int16_t));  // 关 = 直通，零延迟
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
    const int tail = sample_count - frames * 2;
    if (tail > 0) std::memmove(out + frames * 2, in + frames * 2, (size_t) tail * sizeof(int16_t));
    return frames;
}

}  // namespace yieyu
