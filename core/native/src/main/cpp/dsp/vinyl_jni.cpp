/**
 * 味精（vinyl）的 JNI 薄壳。
 *
 * 只做类型转换和参数转发，一行 DSP 逻辑都没有——
 * 内核在 vinyl.h，C ABI 在 vinyl_abi.h，这样纯 JVM / 仪器测试都能覆盖。
 */
#include <jni.h>

#include "vinyl_abi.h"

#include <cstdint>

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeVinyl_nativeCreate(JNIEnv *, jclass, jint sampleRate,
                                                         jint channels) {
    return (jlong) (intptr_t) yieyu_vinyl_create((int) sampleRate, (int) channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeVinyl_nativeDestroy(JNIEnv *, jclass, jlong handle) {
    yieyu_vinyl_destroy((yieyu_vinyl *) (intptr_t) handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeVinyl_nativeSetAmount(JNIEnv *, jclass, jlong handle,
                                                            jfloat amount) {
    yieyu_vinyl_set_amount((yieyu_vinyl *) (intptr_t) handle, amount);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeVinyl_nativeSetFlags(JNIEnv *, jclass, jlong handle,
                                                           jint tube, jint noise, jint wow,
                                                           jint quality, jint lpf,
                                                           jint enabled) {
    auto *v = (yieyu_vinyl *) (intptr_t) handle;
    yieyu_vinyl_set_tube(v, (int) tube);
    yieyu_vinyl_set_noise(v, (int) noise);
    yieyu_vinyl_set_wow(v, (int) wow);
    yieyu_vinyl_set_quality(v, (int) quality);
    yieyu_vinyl_set_lpf(v, (int) lpf);
    yieyu_vinyl_set_enabled(v, (int) enabled);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeVinyl_nativeReset(JNIEnv *, jclass, jlong handle) {
    yieyu_vinyl_reset((yieyu_vinyl *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVinyl_nativeProcess(JNIEnv *env, jclass, jlong handle,
                                                          jobject input, jint inputOffsetSamples,
                                                          jobject output, jint outputOffsetSamples,
                                                          jint sampleCount) {
    auto *v = (yieyu_vinyl *) (intptr_t) handle;
    if (v == nullptr || input == nullptr || output == nullptr || sampleCount <= 0) return 0;

    auto *in = (int16_t *) env->GetDirectBufferAddress(input);
    auto *out = (int16_t *) env->GetDirectBufferAddress(output);
    if (in == nullptr || out == nullptr) return 0;

    return (jint) yieyu_vinyl_process_i16(v, in + inputOffsetSamples, out + outputOffsetSamples,
                                          (int) sampleCount);
}
