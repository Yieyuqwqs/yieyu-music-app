// 歌词居中纯数学 JNI 出口（数学本体见 lyric_center.h）。
// 弹簧单步逐帧调用：结果打包进 jlong（高 32 位滚动量、低 32 位新速度
// 的 float 位模式），零分配、零数组。
#include <jni.h>

#include <cstdint>
#include <cstring>

#include "lyric_center.h"

namespace {

using namespace yieyu::lyric_center;

jlong pack_spring_step(SpringStep step) {
    uint32_t scroll_bits = 0;
    uint32_t velocity_bits = 0;
    std::memcpy(&scroll_bits, &step.scroll_px, sizeof(scroll_bits));
    std::memcpy(&velocity_bits, &step.velocity_px_per_sec, sizeof(velocity_bits));
    return static_cast<jlong>(
        (static_cast<uint64_t>(scroll_bits) << 32) | velocity_bits);
}

}  // namespace

extern "C" {

JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeDesiredCenterPx(
    JNIEnv *, jobject, jint basis, jint reference, jfloat offset_percent,
    jfloat viewport_px, jint root_height_px, jfloat list_top_in_root_px) {
    return desired_center_px(static_cast<Basis>(basis),
                             static_cast<Reference>(reference), offset_percent,
                             viewport_px, root_height_px, list_top_in_root_px);
}

JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeWindowCenterPx(
    JNIEnv *, jobject, jfloat viewport_px, jfloat offset_percent) {
    return window_center_px(viewport_px, offset_percent);
}

JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeContentPaddingPx(
    JNIEnv *, jobject, jfloat viewport_px, jfloat desired_center_px) {
    return content_padding_px(viewport_px, desired_center_px);
}

JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeEstimatedDeltaPx(
    JNIEnv *, jobject, jint target_index, jint anchor_index,
    jint anchor_offset_px, jint anchor_size_px, jfloat estimated_item_px,
    jfloat desired_center_px) {
    return estimated_delta_px(target_index, anchor_index, anchor_offset_px,
                              anchor_size_px, estimated_item_px,
                              desired_center_px);
}

JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeEstimatedItemPx(
    JNIEnv *env, jobject, jintArray sizes, jfloat fallback_px) {
    // sizes 为 null 时不碰 JNI 数组 API，走内核 fallback（已净化非有限值）
    const jsize count = sizes == nullptr ? 0 : env->GetArrayLength(sizes);
    // 可见行数很少，栈缓冲足够；超限只取前 64（中位数口径不变）
    int32_t buffer[64];
    const jsize take = count < 64 ? count : 64;
    if (take > 0) env->GetIntArrayRegion(sizes, 0, take, buffer);
    return estimated_item_px(buffer, take, fallback_px);
}

JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeCoarseScrollOffsetPx(
    JNIEnv *, jobject, jfloat desired_center_px, jfloat estimated_item_px,
    jfloat content_padding_px) {
    return coarse_scroll_offset_px(desired_center_px, estimated_item_px,
                                   content_padding_px);
}

JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeSpringOmega(
    JNIEnv *, jobject, jint scroll_duration_ms) {
    return spring_omega(scroll_duration_ms);
}

JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeSpringStep(
    JNIEnv *, jobject, jfloat delta_px, jfloat velocity_px_per_sec,
    jfloat dt_sec, jfloat omega) {
    return pack_spring_step(
        spring_step(delta_px, velocity_px_per_sec, dt_sec, omega));
}

JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeSettled(
    JNIEnv *, jobject, jfloat delta_px, jfloat velocity_px_per_sec) {
    return settled(delta_px, velocity_px_per_sec) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeLyricCenter_nativeManualActive(
    JNIEnv *, jobject, jlong now_ms, jlong finger_down_at_ms,
    jlong manual_pause_until_ms, jboolean scroll_in_progress,
    jboolean programmatic_scroll, jlong programmatic_grace_until_ms) {
    return manual_active(now_ms, finger_down_at_ms, manual_pause_until_ms,
                         scroll_in_progress == JNI_TRUE,
                         programmatic_scroll == JNI_TRUE,
                         programmatic_grace_until_ms)
               ? JNI_TRUE
               : JNI_FALSE;
}

}  // extern "C"
