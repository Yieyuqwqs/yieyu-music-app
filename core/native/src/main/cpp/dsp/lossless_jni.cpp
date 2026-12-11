/**
 * 假无损检测的 JNI 薄壳。
 *
 * 只做类型转换和参数转发，一行 DSP 逻辑都没有——
 * 内核在 lossless.h，C ABI 在 lossless_abi.h。
 */
#include <jni.h>

#include "lossless_abi.h"

#include <cstdint>

/* DirectByteBuffer 校验：契约是 Kotlin 传的帧数/声道为准，JNI 层自己查容量
 * 与对齐，防越界读。要求 frames*channels*2 <= capacity、地址 2 字节对齐。 */
static bool direct_pcm_ok(JNIEnv *env, jobject buffer, int64_t bytes,
                          const int16_t **out_addr) {
    if (buffer == nullptr || bytes < 0) return false;
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity < 0 || bytes > (int64_t) capacity) return false;
    const uint8_t *base = (const uint8_t *) env->GetDirectBufferAddress(buffer);
    if (base == nullptr || ((uintptr_t) base & 1u) != 0) return false;
    *out_addr = (const int16_t *) base;
    return true;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeLossless_nativeCreate(JNIEnv *, jclass,
                                                             jint sampleRate) {
    return (jlong) (intptr_t) yieyu_lossless_create((int) sampleRate);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeLossless_nativeDestroy(JNIEnv *, jclass,
                                                              jlong handle) {
    yieyu_lossless_destroy((yieyu_lossless *) (intptr_t) handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeLossless_nativeReset(JNIEnv *, jclass,
                                                            jlong handle) {
    yieyu_lossless_reset((yieyu_lossless *) (intptr_t) handle);
}

/** 音频线程：喂交错 PCM16（direct buffer，从其起始地址读 frames 帧） */
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeLossless_nativeFeed(JNIEnv *env, jclass,
                                                           jlong handle, jobject input,
                                                           jint frames, jint channels) {
    auto *h = (yieyu_lossless *) (intptr_t) handle;
    if (h == nullptr || frames <= 0 || channels < 1 || channels > 2) return 0;
    const int16_t *pcm = nullptr;
    if (!direct_pcm_ok(env, input, (int64_t) frames * channels * 2, &pcm)) return 0;
    try {
        return (jint) yieyu_lossless_feed_i16(h, pcm, (int) frames, (int) channels);
    } catch (...) {
        return 0;
    }
}

/**
 * 非音频线程：把报告写进 out[0..4] =
 * [cutoff_hz, drop_db, confidence, verdict, analyzed_seconds]，返回 verdict。
 */
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeLossless_nativeReport(JNIEnv *env, jclass,
                                                             jlong handle, jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 5) return 0;
    yieyu_lossless_report report{};
    const int verdict =
        yieyu_lossless_get_report((yieyu_lossless *) (intptr_t) handle, &report);
    const jfloat values[5] = {report.cutoff_hz, report.drop_db,
                              (jfloat) report.confidence, (jfloat) report.verdict,
                              report.analyzed_seconds};
    env->SetFloatArrayRegion(out, 0, 5, values);
    return (jint) verdict;
}
