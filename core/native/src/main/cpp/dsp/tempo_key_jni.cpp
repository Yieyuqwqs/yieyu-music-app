/*
 * BPM + 调性检测的 JNI 薄壳（内核 tempo_key.h / C ABI tempo_key_abi.h）。
 * 只做句柄还原、DirectByteBuffer 校验与 snapshot 拆包，一行 DSP 都没有。
 */
#include <jni.h>

#include <cstdint>

#include "tempo_key_abi.h"

/* 与 loudness_jni 同一契约：offset/length 为字节，落在容量内且 2 字节对齐 */
static bool direct_range_ok(JNIEnv *env, jobject buffer, int64_t offset,
                            int64_t length, const uint8_t **out_addr) {
    if (buffer == nullptr || offset < 0 || length < 0) return false;
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity < 0) return false; /* 非 direct */
    if (offset + length > (int64_t) capacity) return false;
    const uint8_t *base = (const uint8_t *) env->GetDirectBufferAddress(buffer);
    if (base == nullptr) return false;
    if (((uintptr_t) (base + offset) & 1u) != 0) return false;
    *out_addr = base + offset;
    return true;
}

static inline yieyu_tempo_key *tempo_key_of(jlong handle) {
    return (yieyu_tempo_key *) (intptr_t) handle;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeTempoKey_nativeCreate(
        JNIEnv *, jobject /*thiz*/, jint sampleRate, jint channels) {
    yieyu_tempo_key *core =
            yieyu_tempo_key_create((int) sampleRate, (int) channels);
    return core == nullptr ? 0 : (jlong) (intptr_t) core;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeTempoKey_nativeDestroy(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_tempo_key_destroy(tempo_key_of(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeTempoKey_nativeReset(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_tempo_key_reset(tempo_key_of(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeTempoKey_nativeSetAccumulation(
        JNIEnv *, jobject /*thiz*/, jlong handle, jboolean enabled) {
    yieyu_tempo_key_set_accumulation(tempo_key_of(handle),
                                     enabled == JNI_TRUE ? 1 : 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeTempoKey_nativeFeed(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jobject input,
        jint offsetBytes, jint lengthBytes, jint channels) {
    yieyu_tempo_key *core = tempo_key_of(handle);
    // 声道上限与 create 配置一致（1..8）：先挡住 channels*2 的 int 溢出，
    // 与配置是否一致由内核 feed 校验（不一致返回 0）
    if (core == nullptr || channels <= 0 || channels > 8 || lengthBytes <= 0) {
        return 0;
    }
    const int frame_bytes = (int) channels * 2;
    if (lengthBytes % frame_bytes != 0) return 0;
    const uint8_t *in_bytes = nullptr;
    if (!direct_range_ok(env, input, offsetBytes, lengthBytes, &in_bytes)) {
        return 0;
    }
    try {
        return (jint) yieyu_tempo_key_feed_i16(
                core, (const int16_t *) in_bytes,
                (int) (lengthBytes / frame_bytes), (int) channels);
    } catch (...) {
        return 0;
    }
}

/*
 * snapshot 拆包契约（与 NativeTempoKey.kt 的下标一一对应）：
 *   floats[0..8] = bpm, bpmConfidence, keyPc, keyMinor, keyConfidence,
 *                  energy, analyzedSeconds, pulseStrength, pulseAgeSeconds
 *   longs[0]     = onsetCount
 * 数组长度不足直接返回 false，不写一半。
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeTempoKey_nativeSnapshot(
        JNIEnv *env, jobject /*thiz*/, jlong handle,
        jfloatArray floats, jlongArray longs) {
    yieyu_tempo_key *core = tempo_key_of(handle);
    if (core == nullptr || floats == nullptr || longs == nullptr) {
        return JNI_FALSE;
    }
    if (env->GetArrayLength(floats) < 9 || env->GetArrayLength(longs) < 1) {
        return JNI_FALSE;
    }
    if (env->ExceptionCheck()) return JNI_FALSE;
    yieyu_tempo_key_snapshot snap;
    if (yieyu_tempo_key_get_snapshot(core, &snap) == 0) return JNI_FALSE;
    const jfloat float_values[9] = {
            snap.bpm, snap.bpm_confidence,
            static_cast<jfloat>(snap.key_pc),
            static_cast<jfloat>(snap.key_minor),
            snap.key_confidence, snap.energy, snap.analyzed_seconds,
            snap.pulse_strength, snap.pulse_age_seconds};
    const jlong long_values[1] = {(jlong) snap.onset_count};
    env->SetFloatArrayRegion(floats, 0, 9, float_values);
    env->SetLongArrayRegion(longs, 0, 1, long_values);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

/* 脉冲专用（20fps）：floats[0..1] = pulseStrength, pulseAgeSeconds */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeTempoKey_nativePulse(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray floats) {
    yieyu_tempo_key *core = tempo_key_of(handle);
    if (core == nullptr || floats == nullptr) return JNI_FALSE;
    if (env->GetArrayLength(floats) < 2) return JNI_FALSE;
    if (env->ExceptionCheck()) return JNI_FALSE;
    yieyu_tempo_key_snapshot snap;
    if (yieyu_tempo_key_get_pulse(core, &snap) == 0) return JNI_FALSE;
    const jfloat float_values[2] = {snap.pulse_strength, snap.pulse_age_seconds};
    env->SetFloatArrayRegion(floats, 0, 2, float_values);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

/* 短时色度（和弦估计 2Hz）：floats[0..11] = chroma，floats[12] = energy */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeTempoKey_nativeChroma(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray floats) {
    yieyu_tempo_key *core = tempo_key_of(handle);
    if (core == nullptr || floats == nullptr) return JNI_FALSE;
    if (env->GetArrayLength(floats) < 13) return JNI_FALSE;
    if (env->ExceptionCheck()) return JNI_FALSE;
    jfloat values[13];
    if (yieyu_tempo_key_get_chroma(core, values, &values[12]) == 0) {
        return JNI_FALSE;
    }
    env->SetFloatArrayRegion(floats, 0, 13, values);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}
