/**
 * 高质量变调/变速（相位声码器）的 JNI 薄壳。只做类型转换和参数转发，
 * 内核在 vocoder.h，C ABI 在 vocoder_abi.h。
 */
#include <jni.h>

#include "vocoder_abi.h"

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

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeVocoder_nativeCreate(
        JNIEnv *, jclass, jint sampleRate, jint channels) {
    return (jlong) (intptr_t) yieyu_vocoder_create((int) sampleRate,
                                                    (int) channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeVocoder_nativeDestroy(
        JNIEnv *, jclass, jlong handle) {
    yieyu_vocoder_destroy((yieyu_vocoder *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocoder_nativeSetSpeedPitch(
        JNIEnv *, jclass, jlong handle, jfloat speed, jfloat pitchRatio) {
    return (jint) yieyu_vocoder_set_speed_pitch(
        (yieyu_vocoder *) (intptr_t) handle, (float) speed,
        (float) pitchRatio);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeVocoder_nativeReset(
        JNIEnv *, jclass, jlong handle) {
    yieyu_vocoder_reset((yieyu_vocoder *) (intptr_t) handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeVocoder_nativeFinish(
        JNIEnv *, jclass, jlong handle) {
    yieyu_vocoder_finish((yieyu_vocoder *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocoder_nativeEnded(
        JNIEnv *, jclass, jlong handle) {
    return (jint) yieyu_vocoder_ended((yieyu_vocoder *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocoder_nativeLatencyFrames(
        JNIEnv *, jclass, jlong handle) {
    return (jint) yieyu_vocoder_latency_frames(
        (yieyu_vocoder *) (intptr_t) handle);
}

/* push/pull 的 offset 与帧数都以「帧」计，字节换算乘声道在 Kotlin 侧
 * 已校验整帧，这里按样本数 = frames × channels 校验容量。声道须与
 * create 配置一致：内核按配置声道读写，传错声道会越界，整块拒绝。 */
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocoder_nativePush(
        JNIEnv *env, jclass, jlong handle, jobject input,
        jint inputOffsetSamples, jint sampleCount, jint channels) {
    auto *v = (yieyu_vocoder *) (intptr_t) handle;
    // 短路保证取模时 channels == 配置声道（1..8），不除零
    if (v == nullptr || sampleCount <= 0 ||
        channels != yieyu_vocoder_channels(v) ||
        sampleCount % channels != 0) {
        return 0;
    }
    const uint8_t *in = nullptr;
    if (!direct_range_ok(env, input, (int64_t) inputOffsetSamples * 2,
                         (int64_t) sampleCount * 2, &in)) return 0;
    try {
        return (jint) yieyu_vocoder_push_i16(v, (const int16_t *) in,
                                             (int) (sampleCount / channels));
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeVocoder_nativePull(
        JNIEnv *env, jclass, jlong handle, jobject output,
        jint outputOffsetSamples, jint maxSampleCount, jint channels) {
    auto *v = (yieyu_vocoder *) (intptr_t) handle;
    if (v == nullptr || maxSampleCount <= 0 ||
        channels != yieyu_vocoder_channels(v) ||
        maxSampleCount % channels != 0) {
        return 0;
    }
    const uint8_t *out = nullptr;
    if (!direct_range_ok(env, output, (int64_t) outputOffsetSamples * 2,
                         (int64_t) maxSampleCount * 2, &out)) return 0;
    try {
        return (jint) yieyu_vocoder_pull_i16(
            v, (int16_t *) out, (int) (maxSampleCount / channels));
    } catch (...) {
        return 0;
    }
}
