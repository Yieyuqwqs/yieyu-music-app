/**
 * 四段压缩 + 激励器的 JNI 薄壳。只做类型转换和参数转发，
 * 内核在 multiband.h，C ABI 在 multiband_abi.h。
 */
#include <jni.h>

#include "multiband_abi.h"

#include <cstdint>

/* DirectByteBuffer 校验（与 vocal_jni 同一契约）：以 Kotlin 传的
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

/* 读 4 段 float 数组到栈上；长度不足/异常返回 false */
static bool read_band_array(JNIEnv *env, jfloatArray array, float out[4]) {
    if (array == nullptr || env->GetArrayLength(array) < 4 ||
        env->ExceptionCheck()) {
        return false;
    }
    env->GetFloatArrayRegion(array, 0, 4, out);
    return !env->ExceptionCheck();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeMultiband_nativeCreate(
        JNIEnv *, jclass, jint sampleRate, jint channels) {
    return (jlong) (intptr_t) yieyu_multiband_create((int) sampleRate,
                                                      (int) channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeMultiband_nativeDestroy(
        JNIEnv *, jclass, jlong handle) {
    yieyu_multiband_destroy((yieyu_multiband *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeMultiband_nativeSetParams(
        JNIEnv *env, jclass, jlong handle, jboolean enabled,
        jfloatArray gainDb, jfloatArray thresholdDb, jfloatArray ratio,
        jfloat exciter) {
    auto *m = (yieyu_multiband *) (intptr_t) handle;
    if (m == nullptr) return 0;
    float gain[4], threshold[4], ratios[4];
    if (!read_band_array(env, gainDb, gain) ||
        !read_band_array(env, thresholdDb, threshold) ||
        !read_band_array(env, ratio, ratios)) {
        return 0;
    }
    if (yieyu_multiband_set_params(m, gain, threshold, ratios,
                                   (float) exciter) == 0) {
        return 0;  // 参数被拒时连开关也不动，旧设置整组保留
    }
    yieyu_multiband_set_enabled(m, enabled == JNI_TRUE ? 1 : 0);
    return 1;
}

/* 预设表查询（不依赖句柄）：out[13] = gain[4]+threshold[4]+ratio[4]+exciter */
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeMultiband_nativePresetParams(
        JNIEnv *env, jclass, jint preset, jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 13 ||
        env->ExceptionCheck()) {
        return 0;
    }
    float gain[4], threshold[4], ratio[4], exciter = 0.0f;
    if (yieyu_multiband_preset_params((int) preset, gain, threshold, ratio,
                                      &exciter) == 0) {
        return 0;
    }
    jfloat values[13];
    for (int i = 0; i < 4; ++i) {
        values[i] = gain[i];
        values[4 + i] = threshold[i];
        values[8 + i] = ratio[i];
    }
    values[12] = exciter;
    env->SetFloatArrayRegion(out, 0, 13, values);
    return env->ExceptionCheck() ? 0 : 1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeMultiband_nativeReset(
        JNIEnv *, jclass, jlong handle) {
    yieyu_multiband_reset((yieyu_multiband *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeMultiband_nativeProcess(
        JNIEnv *env, jclass, jlong handle, jobject input,
        jint inputOffsetSamples, jobject output, jint outputOffsetSamples,
        jint sampleCount) {
    auto *m = (yieyu_multiband *) (intptr_t) handle;
    if (m == nullptr || sampleCount <= 0) return 0;
    const uint8_t *in = nullptr;
    const uint8_t *out = nullptr;
    if (!direct_range_ok(env, input, (int64_t) inputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &in)) return 0;
    if (!direct_range_ok(env, output, (int64_t) outputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &out)) return 0;
    try {
        return (jint) yieyu_multiband_process_i16(
            m, (const int16_t *) in, (int16_t *) out, (int) sampleCount);
    } catch (...) {
        return 0;
    }
}
