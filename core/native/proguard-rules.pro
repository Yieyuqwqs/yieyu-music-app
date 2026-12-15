# JNI 动态绑定（RegisterNatives）：只钉唯一符号入口，其余类名可漂移。
-keep class com.yieyu.core.nativebridge.NativeBind { *; }
-keepclassmembers class * {
    native <methods>;
}
# 注册表整类原子注册：任一 native 方法被 shrink 整类注册失败，
# bridge 类与方法防 shrink（类名仍可漂移）。
-keepclasseswithmembers,allowobfuscation class com.yieyu.core.nativebridge.** {
    native <methods>;
}
