/**
 * 人声消除 / 伴奏 + 人声增强的 JNI 薄壳。
 *
 * 只做类型转换和参数转发，一行 DSP 逻辑都没有——
 * 内核在 vocal.h，C ABI 在 vocal_abi.h。
 */
#include <jni.h>

#include "vocal_abi.h"

#include <cstdint>

/*
 * DirectByteBuffer 校验（与 vinyl_jni 同一契约）：以 Kotlin 传的
 * offset/length 为准，不看 position/limit；JNI 层自己查容量/偏移/对齐，
 * 防越界读写。offset/length 单位为字节；要求 0<=offset、length>=0、
 * offset+length<=capacity（int64 防溢出）、地址 2 字节对齐（int16）。
 */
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

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeVocal_nativeCreate(JNIEnv *, jclass, jint sampleRate,
                                                          jint channels) {
    return (jlong) (intptr_t) yieyu_vocal_create((int) sampleRate, (int) channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeVocal_nativeDestroy(JNIEnv *, jclass, jlong handle) {
    yieyu_vocal_destroy((yieyu_vocal *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocal_nativeSetMode(JNIEnv *, jclass, jlong handle,
                                                           jint mode) {
    return (jint) yieyu_vocal_set_mode((yieyu_vocal *) (intptr_t) handle, (int) mode);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocal_nativeSetStrength(JNIEnv *, jclass, jlong handle,
                                                               jfloat strength) {
    return (jint) yieyu_vocal_set_strength((yieyu_vocal *) (intptr_t) handle, (float) strength);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeVocal_nativeReset(JNIEnv *, jclass, jlong handle) {
    yieyu_vocal_reset((yieyu_vocal *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocal_nativeLatencyFrames(JNIEnv *, jclass, jlong handle) {
    return (jint) yieyu_vocal_latency_frames((yieyu_vocal *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocal_nativeCanSeparate(JNIEnv *, jclass, jlong handle) {
    return (jint) yieyu_vocal_can_separate((yieyu_vocal *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocal_nativeProcess(JNIEnv *env, jclass, jlong handle,
                                                           jobject input, jint inputOffsetSamples,
                                                           jobject output,
                                                           jint outputOffsetSamples,
                                                           jint sampleCount) {
    auto *v = (yieyu_vocal *) (intptr_t) handle;
    if (v == nullptr || sampleCount <= 0) return 0;
    /* offset 单位是样本：换算成字节后按容量校验（int64 防溢出） */
    const uint8_t *in = nullptr;
    const uint8_t *out = nullptr;
    if (!direct_range_ok(env, input, (int64_t) inputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &in)) return 0;
    if (!direct_range_ok(env, output, (int64_t) outputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &out)) return 0;
    try {
        return (jint) yieyu_vocal_process_i16(v, (const int16_t *) in,
                                              (int16_t *) out, (int) sampleCount);
    } catch (...) {
        return 0;
    }
}
