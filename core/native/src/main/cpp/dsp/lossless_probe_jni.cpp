/*
 * 假无损鉴别器的 JNI 薄壳。
 *
 * 与 eq31/vinyl 同一套路：jlong 还原成指针，样本永远走 direct buffer 或
 * 一次性 GetShortArrayRegion 拷贝，不在 Kotlin 侧做逐样本循环。
 */
#include <jni.h>

#include <cstdint>

#include "lossless_probe_abi.h"

static inline yieyu_lossless *probe_of(jlong handle) {
    return (yieyu_lossless *) (intptr_t) handle;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeLosslessProbe_nativeCreate(
        JNIEnv *, jobject /*thiz*/, jint sampleRate, jint channels, jint fftSize) {
    yieyu_lossless *probe = yieyu_lossless_create((int) sampleRate, (int) channels, (int) fftSize);
    return probe == nullptr ? 0 : (jlong) (intptr_t) probe;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeLosslessProbe_nativeDestroy(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_lossless_destroy(probe_of(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeLosslessProbe_nativeReset(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_lossless_reset(probe_of(handle));
}

/** 音频线程路径：direct buffer，零拷贝拿地址 */
extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeLosslessProbe_nativeFeedDirect(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jobject buffer, jint lengthBytes) {
    yieyu_lossless *probe = probe_of(handle);
    if (probe == nullptr || buffer == nullptr || lengthBytes <= 0) return;
    auto *address = (const uint8_t *) env->GetDirectBufferAddress(buffer);
    if (address == nullptr) return;
    yieyu_lossless_feed(probe, (const int16_t *) address, (int) (lengthBytes / 2), 0);
}

/** 测试/离线路径：ShortArray（JNI 拷一次，不进热路径） */
extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeLosslessProbe_nativeFeedShorts(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jshortArray pcm, jint channels) {
    yieyu_lossless *probe = probe_of(handle);
    if (probe == nullptr || pcm == nullptr) return;
    const jsize length = env->GetArrayLength(pcm);
    if (length <= 0) return;
    jshort *data = env->GetShortArrayElements(pcm, nullptr);
    if (data == nullptr) return;
    yieyu_lossless_feed(probe, (const int16_t *) data, (int) length, (int) channels);
    env->ReleaseShortArrayElements(pcm, data, JNI_ABORT);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeLosslessProbe_nativeDrain(
        JNIEnv *, jobject /*thiz*/, jlong handle, jint maxFrames) {
    return (jint) yieyu_lossless_drain(probe_of(handle), (int) maxFrames);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeLosslessProbe_nativeReport(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jdoubleArray out) {
    yieyu_lossless *probe = probe_of(handle);
    if (probe == nullptr || out == nullptr) return 0;
    if (env->GetArrayLength(out) < YIEYU_LOSSLESS_SLOTS) return 0;
    double report[YIEYU_LOSSLESS_SLOTS];
    const int written = yieyu_lossless_report(probe, report, YIEYU_LOSSLESS_SLOTS);
    if (written <= 0) return 0;
    env->SetDoubleArrayRegion(out, 0, written, report);
    return (jint) written;
}
