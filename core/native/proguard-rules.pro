# JNI 符号查找依赖 包名 + 类名 + 方法名，混淆后必然 UnsatisfiedLinkError。
# 原规则只列了 NativeAudioBridge/LyricBridge 两个类，后来新增的
# NativeEq31/NativeSecurity 等二十余个桥全靠 app 层规则兜底——
# consumer rules 必须自洽：整包 keep，新增桥类自动覆盖，不再逐个登记。
-keep class com.yieyu.core.nativebridge.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
