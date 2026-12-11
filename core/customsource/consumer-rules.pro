# 沙箱引擎的 JNI 入口不能被 R8 改名/裁掉；宿主绑定走 DSL lambda（无反射），
# 不需要额外 keep 业务类。
-keepclasseswithmembernames class * {
    native <methods>;
}
