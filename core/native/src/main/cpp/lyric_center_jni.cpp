// 歌词居中纯数学 JNI 出口（数学本体见 lyric_center.h）。
// 只暴露两个活口：沉浸锚点位置与歌词窗锚点位置；旧滚动居中的
// 内边距/偏差/弹簧/落稳/手动判定出口已随无调用方清理（头文件
// 数学与 host 测试保留）。
#include <jni.h>

#include <cstdint>

#include "lyric_center.h"

namespace {

using namespace yieyu::lyric_center;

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

}  // extern "C"
