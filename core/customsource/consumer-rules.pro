# 沙箱引擎的 JNI 入口不能被 R8 改名/裁掉；宿主绑定走 DSL lambda（无反射），
# 不需要额外 keep 业务类。
-keep class kotlin.Unit { *; }
# includedescriptorclasses 不能省：native 方法签名里出现的类被改名，
# JNI 按原签名找不到方法与 app 层、core/native 的同条规则对齐；旧版这里漏了它。
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
# 包名 com.dokar.quickjs ≠ Maven groupId io.github.dokar3，写错等于没 keep
# （release 探活必挂、debug 全绿的根因，见 app/proguard-rules.pro 同段注释）
-keep class com.dokar.quickjs.** { *; }
-dontwarn com.dokar.quickjs.**
