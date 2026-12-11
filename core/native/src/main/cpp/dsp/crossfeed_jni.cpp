/**
 * Crossfeed 的 JNI 薄壳：类型转换 + 参数转发，零 DSP 逻辑。
 * 内核在 crossfeed.h，C ABI 在 crossfeed_abi.h。
 */
#include <jni.h>

#include "crossfeed_abi.h"

#include <cstdint>

/* DirectByteBuffer 校验（与 vocal_jni 同一契约）：以 Kotlin 传的
 * offset/length 为准，不看 position/limit；查容量/偏移/对齐防越界。 */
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
Java_com_yieyu_core_nativebridge_NativeCrossfeed_nativeCreate(
        JNIEnv *, jobject /*thiz*/, jint sampleRate, jint channels) {
    return (jlong) (intptr_t) yieyu_crossfeed_create((int) sampleRate, (int) channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeCrossfeed_nativeDestroy(
        JNIEnv *, jclass, jlong handle) {
    yieyu_crossfeed_destroy((yieyu_crossfeed *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeCrossfeed_nativeSetStrength(
        JNIEnv *, jobject /*thiz*/, jlong handle, jfloat strength) {
    return (jint) yieyu_crossfeed_set_strength(
            (yieyu_crossfeed *) (intptr_t) handle, (float) strength);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeCrossfeed_nativeReset(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_crossfeed_reset((yieyu_crossfeed *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeCrossfeed_nativeDelaySamples(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    return (jint) yieyu_crossfeed_delay_samples((yieyu_crossfeed *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeCrossfeed_nativeProcess(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jobject input,
        jint inputOffsetSamples, jobject output, jint outputOffsetSamples,
        jint sampleCount) {
    auto *cf = (yieyu_crossfeed *) (intptr_t) handle;
    if (cf == nullptr || sampleCount <= 0) return 0;
    const uint8_t *in = nullptr;
    const uint8_t *out = nullptr;
    if (!direct_range_ok(env, input, (int64_t) inputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &in)) return 0;
    if (!direct_range_ok(env, output, (int64_t) outputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &out)) return 0;
    try {
        return (jint) yieyu_crossfeed_process_i16(
                cf, (const int16_t *) in, (int16_t *) out, (int) sampleCount);
    } catch (...) {
        return 0;
    }
}
