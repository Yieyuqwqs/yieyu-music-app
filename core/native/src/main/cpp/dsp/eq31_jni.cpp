/*
 * 31 段均衡器的 JNI 薄壳。
 *
 * 这一层只做三件事：把 jlong 还原成会话指针、把 FloatArray 拷成参数、
 * 把 DirectByteBuffer 的地址交给 C ABI。样本本身不经过 Kotlin 数组。
 */
#include <jni.h>

#include <cstdint>
#include <cstring>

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


#include "eq31_abi.h"

#include "eq31_presets.h"

static inline yieyu_eq31 *eq31_of(jlong handle) {
    return (yieyu_eq31 *) (intptr_t) handle;
}

/* 曲线表：挂在 NativeAudioBridge 上（那边是唯一持有 .so 的对象），不经过会话 */
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeEqPresetCount(
        JNIEnv *, jobject /*thiz*/) {
    return (jint) yieyu_eq31_preset_count();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeEqPresetGains(
        JNIEnv *env, jobject /*thiz*/, jint preset, jfloatArray out) {
    if (out == nullptr) return 0;
    if (env->GetArrayLength(out) < yieyu::EQ31_PRESET_BANDS) return 0;
    if (env->ExceptionCheck()) return 0;
    float table[yieyu::EQ31_PRESET_BANDS];
    const int written = yieyu_eq31_preset_gains((int) preset, table, yieyu::EQ31_PRESET_BANDS);
    if (written <= 0) return 0;
    env->SetFloatArrayRegion(out, 0, written, table);
    if (env->ExceptionCheck()) return 0;
    return (jint) written;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeEq31_nativeCreate(
        JNIEnv *env, jobject /*thiz*/, jint sampleRate, jint channels) {
    yieyu_eq31 *eq = yieyu_eq31_create((int) sampleRate, (int) channels);
    return eq == nullptr ? 0 : (jlong) (intptr_t) eq;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeEq31_nativeDestroy(
        JNIEnv *env, jobject /*thiz*/, jlong handle) {
    yieyu_eq31_destroy(eq31_of(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeEq31_nativeSetGains31(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray gains) {
    yieyu_eq31 *eq = eq31_of(handle);
    if (eq == nullptr || gains == nullptr) return;
    jsize length = env->GetArrayLength(gains);
    if (env->ExceptionCheck()) return;
    if (length <= 0) return;
    float stack[31] = {0.0f};
    jsize copy = length < 31 ? length : 31;
    env->GetFloatArrayRegion(gains, 0, copy, stack);
    if (env->ExceptionCheck()) return;
    /* 长度 10 = 十段增益（abi 层分发并切 bands=10），无需新 JNI 签名 */
    yieyu_eq31_set_gains31(eq, stack, (int) copy);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeEq31_nativeSetBands(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jint bands) {
    yieyu_eq31_set_bands(eq31_of(handle), (int) bands);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeEq31_nativeSetEnabled(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jboolean enabled) {
    yieyu_eq31_set_enabled(eq31_of(handle), enabled != JNI_FALSE ? 1 : 0);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeEq31_nativeSetHeadroom(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jboolean enabled) {
    yieyu_eq31_set_headroom(eq31_of(handle), enabled != JNI_FALSE ? 1 : 0);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeEq31_nativeReset(
        JNIEnv *env, jobject /*thiz*/, jlong handle) {
    yieyu_eq31_reset(eq31_of(handle));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeEq31_nativeProcess(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jobject input, jobject output,
        jint lengthBytes) {
    yieyu_eq31 *eq = eq31_of(handle);
    if (eq == nullptr || lengthBytes <= 0 || (lengthBytes & 1) != 0) return 0;
    const uint8_t *inBytes = nullptr;
    const uint8_t *outBytes = nullptr;
    if (!direct_range_ok(env, input, 0, lengthBytes, &inBytes)) return 0;
    if (!direct_range_ok(env, output, 0, lengthBytes, &outBytes)) return 0;
    try {
        return (jint) yieyu_eq31_process_i16(
                eq,
                (const int16_t *) inBytes,
                (int16_t *) outBytes,
                (int) (lengthBytes / 2));
    } catch (...) {
        return 0;
    }
}
