/*
 * 31 段均衡器的 JNI 薄壳。
 *
 * 这一层只做三件事：把 jlong 还原成会话指针、把 FloatArray 拷成参数、
 * 把 DirectByteBuffer 的地址交给 C ABI。样本本身不经过 Kotlin 数组。
 */
#include <jni.h>

#include <cstdint>
#include <cstring>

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
    float table[yieyu::EQ31_PRESET_BANDS];
    const int written = yieyu_eq31_preset_gains((int) preset, table, yieyu::EQ31_PRESET_BANDS);
    if (written <= 0) return 0;
    env->SetFloatArrayRegion(out, 0, written, table);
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
    if (length <= 0) return;
    float stack[31];
    jsize copy = length < 31 ? length : 31;
    env->GetFloatArrayRegion(gains, 0, copy, stack);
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
    if (eq == nullptr || input == nullptr || output == nullptr || lengthBytes <= 0) return 0;

    auto *inBytes = (const uint8_t *) env->GetDirectBufferAddress(input);
    auto *outBytes = (uint8_t *) env->GetDirectBufferAddress(output);
    if (inBytes == nullptr || outBytes == nullptr) return 0;  /* 非 direct：让 Kotlin 侧回退 */

    return (jint) yieyu_eq31_process_i16(
            eq,
            (const int16_t *) inBytes,
            (int16_t *) outBytes,
            (int) (lengthBytes / 2));
}
