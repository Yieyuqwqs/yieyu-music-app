# JNI 动态绑定（RegisterNatives）：只钉唯一符号入口，其余类名可漂移。
-keep class com.yieyu.core.nativebridge.NativeBind { *; }
-keepclassmembers,allowobfuscation class * {
    native <methods>;
}
