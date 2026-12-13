/*
 * 响度测量的 JNI 薄壳（内核 loudness.h / C ABI loudness_abi.h）。
 *
 * 只做三件事：jlong 还原会话指针、校验 DirectByteBuffer 后把地址交给
 * C ABI、把 snapshot struct 拆进 Kotlin 的 DoubleArray/LongArray。
 * 样本不经过 Kotlin 数组；feed 路径零分配。
 */
#include <jni.h>

#include <cstdint>

#include "loudness_abi.h"

/* 与 eq31_jni 同一契约：offset/length 为字节，要求落在容量内且 2 字节对齐 */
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

static inline yieyu_loudness *loudness_of(jlong handle) {
    return (yieyu_loudness *) (intptr_t) handle;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeLoudness_nativeCreate(
        JNIEnv *, jobject /*thiz*/, jint sampleRate, jint channels) {
    yieyu_loudness *meter = yieyu_loudness_create((int) sampleRate, (int) channels);
    return meter == nullptr ? 0 : (jlong) (intptr_t) meter;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeLoudness_nativeDestroy(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_loudness_destroy(loudness_of(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeLoudness_nativeReset(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_loudness_reset(loudness_of(handle));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeLoudness_nativeFeed(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jobject input,
        jint lengthBytes, jint channels) {
    yieyu_loudness *meter = loudness_of(handle);
    // 声道须与 create 配置一致（1..8）：不一致整块拒绝，也挡住
    // channels*2 在 int 里溢出
    if (meter == nullptr || channels != yieyu_loudness_channels(meter) ||
        lengthBytes <= 0) return 0;
    const int frame_bytes = (int) channels * 2;
    if (lengthBytes % frame_bytes != 0) return 0;
    const uint8_t *in_bytes = nullptr;
    if (!direct_range_ok(env, input, 0, lengthBytes, &in_bytes)) return 0;
    try {
        return (jint) yieyu_loudness_feed_i16(
                meter, (const int16_t *) in_bytes, (int) (lengthBytes / frame_bytes));
    } catch (...) {
        return 0;
    }
}

/*
 * snapshot 拆包契约（与 NativeLoudness.kt 的下标常量一一对应）：
 *   doubles[0..5] = momentary / shortTerm / integrated LUFS,
 *                   truePeak dBTP, samplePeak dBFS, durationSeconds
 *   longs[0..1]   = frames, gatedBlocks
 * 数组长度不足直接返回 false，不写一半。
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeLoudness_nativeSnapshot(
        JNIEnv *env, jobject /*thiz*/, jlong handle,
        jdoubleArray doubles, jlongArray longs) {
    yieyu_loudness *meter = loudness_of(handle);
    if (meter == nullptr || doubles == nullptr || longs == nullptr) return JNI_FALSE;
    if (env->GetArrayLength(doubles) < 6 || env->GetArrayLength(longs) < 2) {
        return JNI_FALSE;
    }
    if (env->ExceptionCheck()) return JNI_FALSE;
    yieyu_loudness_snapshot snap;
    if (yieyu_loudness_get_snapshot(meter, &snap) == 0) return JNI_FALSE;
    const jdouble double_values[6] = {
            snap.momentary_lufs, snap.short_term_lufs, snap.integrated_lufs,
            snap.true_peak_dbtp, snap.sample_peak_dbfs, snap.duration_seconds};
    const jlong long_values[2] = {(jlong) snap.frames, (jlong) snap.gated_blocks};
    env->SetDoubleArrayRegion(doubles, 0, 6, double_values);
    env->SetLongArrayRegion(longs, 0, 2, long_values);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}
