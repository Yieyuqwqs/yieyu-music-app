/**
 * 专业工具批的 JNI 薄壳：8D 独立句柄（NativeOrbit8d）、DJ 混音数学
 * （NativeDjMix）、调音器 YIN（NativeTuner）、节拍器（NativeMetronome）、
 * 情绪曲线融合（NativeEmotionCurve）。零 DSP 逻辑，只做类型转换与
 * 数组边界校验；内核在各自头文件里，主机数值验证覆盖。
 */
#include <jni.h>

#include "dj_mix.h"
#include "emotion_curve.h"
#include "metronome_abi.h"
#include "orbit8d_abi.h"
#include "tuner.h"

#include <cstdint>
#include <vector>

namespace {

bool direct_range_ok(JNIEnv *env, jobject buffer, int64_t offset,
                     int64_t length, const uint8_t **out_addr) {
    if (buffer == nullptr || offset < 0 || length < 0) return false;
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity < 0) return false;
    if (offset + length > (int64_t) capacity) return false;
    const uint8_t *base = (const uint8_t *) env->GetDirectBufferAddress(buffer);
    if (base == nullptr) return false;
    if (((uintptr_t) (base + offset) & 1u) != 0) return false;
    *out_addr = base + offset;
    return true;
}

}  // namespace

// ---- NativeOrbit8d（独立句柄；会话内接线走 audio_engine.h）----
extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeOrbit8d_nativeCreate(
        JNIEnv *, jobject /*thiz*/, jint sampleRate, jint channels) {
    return (jlong) (intptr_t) yieyu_orbit8d_create((int) sampleRate,
                                                    (int) channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeOrbit8d_nativeDestroy(
        JNIEnv *, jclass, jlong handle) {
    yieyu_orbit8d_destroy((yieyu_orbit8d *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeOrbit8d_nativeSetParams(
        JNIEnv *, jobject /*thiz*/, jlong handle, jfloat speedHz,
        jfloat strength) {
    auto *o = (yieyu_orbit8d *) (intptr_t) handle;
    if (o == nullptr) return 0;
    const int speed_ok = yieyu_orbit8d_set_speed(o, (float) speedHz);
    const int strength_ok = yieyu_orbit8d_set_strength(o, (float) strength);
    return (speed_ok != 0 && strength_ok != 0) ? 1 : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeOrbit8d_nativeReset(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_orbit8d_reset((yieyu_orbit8d *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeOrbit8d_nativeProcess(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jobject input,
        jint inputOffsetSamples, jobject output, jint outputOffsetSamples,
        jint sampleCount) {
    auto *o = (yieyu_orbit8d *) (intptr_t) handle;
    if (o == nullptr || sampleCount <= 0) return 0;
    const uint8_t *in = nullptr;
    const uint8_t *out = nullptr;
    if (!direct_range_ok(env, input, (int64_t) inputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &in)) return 0;
    if (!direct_range_ok(env, output, (int64_t) outputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &out)) return 0;
    try {
        return (jint) yieyu_orbit8d_process_i16(
                o, (const int16_t *) in, (int16_t *) out, (int) sampleCount);
    } catch (...) {
        return 0;
    }
}

// ---- NativeDjMix（无状态数学）----
extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeDjMix_nativeCrossfadeGains(
        JNIEnv *env, jobject /*thiz*/, jfloat x, jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 2 ||
        env->ExceptionCheck()) {
        return;
    }
    const auto gains = yieyu::dj::crossfadeGains((float) x);
    jfloat values[2] = {gains.gain_a, gains.gain_b};
    env->SetFloatArrayRegion(out, 0, 2, values);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeDjMix_nativeSyncRatio(
        JNIEnv *env, jobject /*thiz*/, jfloat bpmA, jfloat bpmB,
        jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 3 ||
        env->ExceptionCheck()) {
        return;
    }
    const auto sync = yieyu::dj::syncRatio((float) bpmA, (float) bpmB);
    jfloat values[3] = {sync.ratio, sync.reachable ? 1.0f : 0.0f,
                        sync.effective_bpm};
    env->SetFloatArrayRegion(out, 0, 3, values);
}

// ---- NativeTuner（YIN）----
extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeTuner_nativeDetect(
        JNIEnv *env, jobject /*thiz*/, jfloatArray samples, jint sampleRate,
        jfloatArray out) {
    if (samples == nullptr || out == nullptr ||
        env->GetArrayLength(out) < 3 || env->ExceptionCheck()) {
        return;
    }
    const jsize count = env->GetArrayLength(samples);
    if (count <= 0 || count > 65536) return;
    jfloat *buffer = env->GetFloatArrayElements(samples, nullptr);
    if (buffer == nullptr) return;
    // scratch 线程局部复用：录音线程逐帧调用不分配
    thread_local std::vector<float> scratch;
    yieyu::tuner::PitchResult result;
    try {
        result = yieyu::tuner::detectPitch(buffer, (int) count,
                                           (int) sampleRate, scratch);
    } catch (...) {
        result = yieyu::tuner::PitchResult();
    }
    env->ReleaseFloatArrayElements(samples, buffer, JNI_ABORT);
    jfloat values[3] = {result.hz, result.clarity, result.rms};
    env->SetFloatArrayRegion(out, 0, 3, values);
}

// ---- NativeMetronome ----
extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeMetronome_nativeCreate(
        JNIEnv *, jobject /*thiz*/, jint sampleRate, jint channels) {
    return (jlong) (intptr_t) yieyu_metronome_create((int) sampleRate,
                                                     (int) channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeMetronome_nativeDestroy(
        JNIEnv *, jclass, jlong handle) {
    yieyu_metronome_destroy((yieyu_metronome *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeMetronome_nativeSetParams(
        JNIEnv *, jobject /*thiz*/, jlong handle, jfloat bpm,
        jint beatsPerBar, jint accentMask, jfloat volume) {
    auto *m = (yieyu_metronome *) (intptr_t) handle;
    if (m == nullptr) return 0;
    const int bpm_ok = yieyu_metronome_set_bpm(m, (float) bpm);
    const int beats_ok =
        yieyu_metronome_set_beats(m, (int) beatsPerBar, (int) accentMask);
    const int volume_ok = yieyu_metronome_set_volume(m, (float) volume);
    return (bpm_ok != 0 && beats_ok != 0 && volume_ok != 0) ? 1 : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeMetronome_nativeStart(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_metronome_start((yieyu_metronome *) (intptr_t) handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeMetronome_nativeStop(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_metronome_stop((yieyu_metronome *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeMetronome_nativeRender(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jshortArray out,
        jint frames) {
    auto *m = (yieyu_metronome *) (intptr_t) handle;
    if (m == nullptr || out == nullptr || frames <= 0) return 0;
    // 内核按配置声道写 frames*channels 个样本，容量须按样本数查（int64 防溢出）
    if (env->GetArrayLength(out) <
            (int64_t) frames * yieyu_metronome_channels(m) ||
        env->ExceptionCheck()) return 0;
    jshort *buffer = env->GetShortArrayElements(out, nullptr);
    if (buffer == nullptr) return 0;
    int rendered = 0;
    try {
        rendered = yieyu_metronome_render_i16(m, (int16_t *) buffer,
                                              (int) frames);
    } catch (...) {
        rendered = 0;
    }
    env->ReleaseShortArrayElements(out, buffer, 0);
    return (jint) rendered;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeMetronome_nativeBeatState(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 3 ||
        env->ExceptionCheck()) {
        return;
    }
    float values[3] = {-1.0f, 0.0f, 0.0f};
    yieyu_metronome_beat_state((yieyu_metronome *) (intptr_t) handle, values,
                               3);
    env->SetFloatArrayRegion(out, 0, 3, values);
}

// ---- NativeEmotionCurve ----
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeEmotionCurve_nativeCompute(
        JNIEnv *env, jobject /*thiz*/, jfloatArray valence,
        jfloatArray arousal, jfloatArray energy, jfloat bpm,
        jfloatArray intensityOut, jfloatArray moodOut,
        jintArray climaxOut, jfloatArray metaOut) {
    if (valence == nullptr || arousal == nullptr || energy == nullptr ||
        intensityOut == nullptr || moodOut == nullptr ||
        climaxOut == nullptr || metaOut == nullptr) {
        return -1;
    }
    const jsize count = env->GetArrayLength(valence);
    if (env->ExceptionCheck() || count < 2 || count > 512 ||
        env->GetArrayLength(arousal) < count ||
        env->GetArrayLength(energy) < count ||
        env->GetArrayLength(intensityOut) < count ||
        env->GetArrayLength(moodOut) < count ||
        env->GetArrayLength(metaOut) < 2) {
        return -1;
    }
    std::vector<float> v((size_t) count), a((size_t) count), e((size_t) count);
    env->GetFloatArrayRegion(valence, 0, count, v.data());
    env->GetFloatArrayRegion(arousal, 0, count, a.data());
    env->GetFloatArrayRegion(energy, 0, count, e.data());
    if (env->ExceptionCheck()) return -1;
    yieyu::emotion::CurveResult result;
    try {
        result = yieyu::emotion::computeCurve(v.data(), a.data(), e.data(),
                                              (int) count, (float) bpm);
    } catch (...) {
        return -1;
    }
    if ((int) result.intensity.size() != count) return -1;
    env->SetFloatArrayRegion(intensityOut, 0, count, result.intensity.data());
    env->SetFloatArrayRegion(moodOut, 0, count, result.mood.data());
    jfloat meta[2] = {result.energy_coverage, result.mean_intensity};
    env->SetFloatArrayRegion(metaOut, 0, 2, meta);
    const jsize climax_capacity = env->GetArrayLength(climaxOut) / 3;
    const int written = (int) std::min<size_t>(
        result.climaxes.size(), (size_t) std::max<jsize>(climax_capacity, 0));
    std::vector<jint> climax((size_t) written * 3);
    for (int i = 0; i < written; ++i) {
        climax[(size_t) i * 3] = result.climaxes[(size_t) i].start;
        climax[(size_t) i * 3 + 1] = result.climaxes[(size_t) i].end;
        climax[(size_t) i * 3 + 2] = result.climaxes[(size_t) i].peak;
    }
    if (written > 0) {
        env->SetIntArrayRegion(climaxOut, 0, written * 3, climax.data());
    }
    return (jint) written;
}
