/**
 * 动态范围扩展器的 JNI 薄壳。只做类型转换和参数转发，
 * 内核在 expander.h，C ABI 在 expander_abi.h。
 */
#include <jni.h>

#include "expander_abi.h"

#include <cstdint>

/* DirectByteBuffer 校验（与 multiband_jni 同一契约）：以 Kotlin 传的
 * offset/length 为准，查容量/偏移/对齐，防越界读写。单位字节。 */
static bool direct_range_ok(JNIEnv *env, jobject buffer, int64_t offset,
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

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeExpander_nativeCreate(
        JNIEnv *, jclass, jint sampleRate, jint channels) {
    return (jlong) (intptr_t) yieyu_expander_create((int) sampleRate,
                                                     (int) channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeExpander_nativeDestroy(
        JNIEnv *, jclass, jlong handle) {
    yieyu_expander_destroy((yieyu_expander *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeExpander_nativeSetParams(
        JNIEnv *, jclass, jlong handle, jboolean enabled, jint mode,
        jfloat thresholdDb, jfloat ratio, jfloat attackMs,
        jfloat releaseMs) {
    auto *e = (yieyu_expander *) (intptr_t) handle;
    if (e == nullptr) return 0;
    if (yieyu_expander_set_params(e, (int) mode, (float) thresholdDb,
                                  (float) ratio, (float) attackMs,
                                  (float) releaseMs) == 0) {
        return 0;  // 参数被拒时连开关也不动，旧设置整组保留
    }
    yieyu_expander_set_enabled(e, enabled == JNI_TRUE ? 1 : 0);
    return 1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeExpander_nativeReset(
        JNIEnv *, jclass, jlong handle) {
    yieyu_expander_reset((yieyu_expander *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeExpander_nativeProcess(
        JNIEnv *env, jclass, jlong handle, jobject input,
        jint inputOffsetSamples, jobject output, jint outputOffsetSamples,
        jint sampleCount) {
    auto *e = (yieyu_expander *) (intptr_t) handle;
    if (e == nullptr || sampleCount <= 0) return 0;
    const uint8_t *in = nullptr;
    const uint8_t *out = nullptr;
    if (!direct_range_ok(env, input, (int64_t) inputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &in)) return 0;
    if (!direct_range_ok(env, output, (int64_t) outputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &out)) return 0;
    try {
        return (jint) yieyu_expander_process_i16(
            e, (const int16_t *) in, (int16_t *) out, (int) sampleCount);
    } catch (...) {
        return 0;
    }
}
