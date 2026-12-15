# 沙箱引擎 JNI 入口：只保带 native 方法的类名与回调接口成员，不整包 keep。
-keep class kotlin.Unit { *; }
-keepclasseswithmembernames class com.dokar.quickjs.** {
    native <methods>;
}
-keepclassmembers interface com.dokar.quickjs.** { *; }
-dontwarn com.dokar.quickjs.**
