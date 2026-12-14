/** 空气感激励器的 JNI 薄壳。只做类型转换和参数转发，内核在 air.h，
 * C ABI 在 air_abi.h。 */
#include <jni.h>

#include "air_abi.h"

#include <cstdint>

/* DirectByteBuffer 校验（与 expander_jni 同一契约）：以 Kotlin 传的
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
Java_com_yieyu_core_nativebridge_NativeAir_nativeCreate(
        JNIEnv *, jclass, jint sampleRate, jint channels) {
    return (jlong) (intptr_t) yieyu_air_create((int) sampleRate,
                                                (int) channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAir_nativeDestroy(
        JNIEnv *, jclass, jlong handle) {
    yieyu_air_destroy((yieyu_air *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAir_nativeSetParams(
        JNIEnv *, jclass, jlong handle, jboolean enabled, jfloat amount) {
    return (jint) yieyu_air_set_params(
            (yieyu_air *) (intptr_t) handle, enabled == JNI_TRUE ? 1 : 0,
            (float) amount);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAir_nativeReset(
        JNIEnv *, jclass, jlong handle) {
    yieyu_air_reset((yieyu_air *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAir_nativeProcess(
        JNIEnv *env, jclass, jlong handle, jobject input,
        jint inputOffsetSamples, jobject output, jint outputOffsetSamples,
        jint sampleCount) {
    auto *a = (yieyu_air *) (intptr_t) handle;
    if (a == nullptr || sampleCount <= 0) return 0;
    const uint8_t *in = nullptr;
    const uint8_t *out = nullptr;
    if (!direct_range_ok(env, input, (int64_t) inputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &in)) return 0;
    if (!direct_range_ok(env, output, (int64_t) outputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &out)) return 0;
    try {
        return (jint) yieyu_air_process_i16(
            a, (const int16_t *) in, (int16_t *) out, (int) sampleCount);
    } catch (...) {
        return 0;
    }
}
