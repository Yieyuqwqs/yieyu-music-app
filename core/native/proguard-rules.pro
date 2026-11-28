# JNI 符号查找依赖 包名 + 类名 + 方法名，混淆后必然 UnsatisfiedLinkError
-keep class com.yieyu.core.nativebridge.NativeAudioBridge { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.yieyu.core.nativebridge.NativeAudioBridge {
    native <methods>;
}

-keep class com.yieyu.core.nativebridge.LyricBridge { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.yieyu.core.nativebridge.LyricBridge {
    native <methods>;
}
