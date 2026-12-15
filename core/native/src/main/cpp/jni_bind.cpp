// JNI 动态绑定入口：唯一导出符号，其余 bridge 方法走 RegisterNatives
// （注册表由 scripts/gen_jni_register.py 构建期生成，类名不进 .so）。
#include <jni.h>

extern "C" bool yieyu_register_natives(JNIEnv* env, jclass target, jint id);

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeBind_nativeBind(
        JNIEnv* env, jclass, jclass target, jint id) {
    return yieyu_register_natives(env, target, id) ? JNI_TRUE : JNI_FALSE;
}
