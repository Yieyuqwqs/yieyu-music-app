# 沙箱引擎的 JNI 入口不能被 R8 改名/裁掉；宿主绑定走 DSL lambda（无反射），
# 不需要额外 keep 业务类。dokar3 QuickJS 的 native 层按类名/方法名
# 回调 Kotlin，整包 keep（与 app/proguard-rules.pro 同口径）。
# 唯一例外 kotlin.Unit：alpha13 native 转换层（jobject_to_js_value.c）
# 对其它类型走 IsInstanceOf，唯独 Unit 靠类名字符串 strcmp("kotlin.Unit")
# 识别，R8 改名（如 I4.y）后任何 Unit 跨桥都抛
# "Cannot convert java type 'I4.y' to a js value"（release 真机导入
# 落雪脚本顶层 lx.send 即炸，debug 不混淆全绿）。宿主绑定已改回 null
# 不再让 Unit 跨桥，这里 keep 是纵深防御：库内部/将来新增绑定只要有
# Unit 经过转换层，类名必须还在。只 keep 这一个 stdlib 类，成本可忽略。
-keep class kotlin.Unit { *; }
# includedescriptorclasses 不能省：native 方法签名里出现的类被改名，
# JNI 按原签名找不到方法（与 app 层、core/native 的同条规则对齐；
# 旧版这里漏了它，只靠 app 层规则兜底，consumer rules 不自洽）。
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
# 包名 com.dokar.quickjs ≠ Maven groupId io.github.dokar3，写错等于没 keep
# （release 探活必挂、debug 全绿的根因，见 app/proguard-rules.pro 同段注释）
-keep class com.dokar.quickjs.** { *; }
-dontwarn com.dokar.quickjs.**
