/*
 * 假无损鉴别器的 JNI 薄壳。
 *
 * 与 eq31/vinyl 同一套路：jlong 还原成指针，样本永远走 direct buffer 或
 * 一次性 GetShortArrayRegion 拷贝，不在 Kotlin 侧做逐样本循环。
 */
#include <jni.h>

#include <cstdint>

/*
 * DirectByteBuffer 校验（条目 3）：契约是 Kotlin 传的 offset/length 为准，
 * 不看 position/limit；JNI 层必须自己查容量/偏移/对齐，防越界读写。
 * offset/length 单位为字节；要求 0<=offset、length>=0、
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
    if (probe == nullptr || lengthBytes <= 0 || (lengthBytes & 1) != 0) return;
    const uint8_t *address = nullptr;
    if (!direct_range_ok(env, buffer, 0, lengthBytes, &address)) return;
    yieyu_lossless_feed(probe, (const int16_t *) address, (int) (lengthBytes / 2), 0);
}

/** 测试/离线路径：ShortArray（JNI 拷一次，不进热路径） */
extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeLosslessProbe_nativeFeedShorts(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jshortArray pcm, jint channels) {
    yieyu_lossless *probe = probe_of(handle);
    if (probe == nullptr || pcm == nullptr) return;
    const jsize length = env->GetArrayLength(pcm);
    if (env->ExceptionCheck() || length <= 0) return;
    if (channels < 0 || channels > 8) return;
    jshort *data = env->GetShortArrayElements(pcm, nullptr);
    if (data == nullptr) return; /* 异常已挂起，直接返回 */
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
    if (env->ExceptionCheck()) return 0;
    double report[YIEYU_LOSSLESS_SLOTS];
    const int written = yieyu_lossless_report(probe, report, YIEYU_LOSSLESS_SLOTS);
    if (written <= 0) return 0;
    env->SetDoubleArrayRegion(out, 0, written, report);
    if (env->ExceptionCheck()) return 0;
    return (jint) written;
}
