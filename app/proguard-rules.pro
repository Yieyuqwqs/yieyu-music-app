# OkHttp / kotlinx.serialization 基础规则
-keepattributes Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations, AnnotationDefault
-dontwarn okhttp3.**
-dontwarn org.jetbrains.annotations.**
-keep,includedescriptorclasses class com.yieyu.**$$serializer { *; }
-keepclassmembers class com.yieyu.** { *** Companion; }
-keepclasseswithmembers class com.yieyu.** { kotlinx.serialization.KSerializer serializer(...); }

# R8 规则（第 10 轮打开混淆时补的）

-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,Exceptions

# --- kotlinx.serialization -------------------------------------------------
# 序列化依赖「编译期生成的 Companion.serializer()」，混淆掉就再也找不到序列化器
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
# object 形式的 @Serializable：保住 INSTANCE 与 serializer()
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.yieyu.core.network.model.** { *; }
-keep,includedescriptorclasses class com.yieyu.core.network.config.** { *; }

# --- JNI（C/C++） -----------------------------------------------------------
# so 里的符号是按「包名_类名_方法名」拼出来的，类名一改就 UnsatisfiedLinkError
-keep class com.yieyu.core.nativebridge.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# --- 枚举 ----------------------------------------------------------------
# PlaybackStore / 设置里用 enumValueOf 反序列化，名字必须保留
-keepclassmembers enum com.yieyu.core.domain.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum com.yieyu.core.player.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# --- 崩溃页 ---------------------------------------------------------------
# CrashActivity 用反射式兜底（Compose 渲染失败时退化到原生 View），保留入口
-keep class com.yieyu.music.CrashActivity { *; }

# --- 第三方 ---------------------------------------------------------------
-dontwarn org.jetbrains.annotations.**
-dontwarn kotlinx.serialization.**
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# --- Lyricon 协议（vendoring） ----------------------------
# ------------------ Song/ProviderInfo 是跨进程 Parcelable，中心服务按类名找 CREATOR；AIDL Stub/Proxy 的 descriptor 也是类名字符串。
-keep class io.github.proify.lyricon.** { *; }

# 防泄露硬化补全（2026-12-12）：逐项对应真实反射/跨进程/JNI 入口，
# 不是「保险起见全 keep」——keep 得越多，混淆越没意义。

# --- 枚举：全域（原规则只覆盖 domain/player，app 层 TapSensitivity /
# FocusSoundMode / RecordingFormat 同样用 valueOf 按名字反序列化，漏了就是 release 专属崩溃）。
-keepclassmembers enum com.yieyu.** {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# --- QuickJS 沙箱（dokar3）：JNI 入口类与回调接口靠类名/方法名绑定，
# 引擎的 native 层按签名回调 Kotlin。
-keep class com.dokar.quickjs.** { *; }
-dontwarn com.dokar.quickjs.**
# alpha13 native 转换层唯独对 Unit 靠类名字符串 strcmp("kotlin.Unit"
# ) 识别（其余类型走 IsInstanceOf 平台类）。
-keep class kotlin.Unit { *; }

# --- Hilt/Dagger：官方 AAR 自带 consumer rules 生成代码本可混淆。
-keep class dagger.hilt.android.internal.managers.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager { *; }
-keep,allowobfuscation @interface dagger.hilt.EntryPoint
-keep,allowoptimization @interface dagger.hilt.EntryPoint
-dontwarn dagger.hilt.**
-dontwarn javax.inject.**

# --- Media3：AAR 自带 consumer rules；补 dontwarn 与服务入口。
-keep interface androidx.media3.session.** { *; }
-dontwarn androidx.media3.**

# --- Parcelable / AIDL（通用兜底，Lyricon 整包已在上面 keep）：
# CREATOR 按字段名反射查找；AIDL Stub 的 descriptor 是接口类名字符串。
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
-keep class **$Stub { *; }
-keep class **$Stub$Proxy { *; }

# --- ViewModel：navigation-compose + Hilt 工厂按类构造，
# SavedState 恢复路径可能反射无参/单参构造器。
-keep class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}

# --- Compose：运行时靠类引用而非类名字符串，官方 rules 已覆盖；
# 只补 dontwarn，避免可选依赖缺失把 R8 判死。
-dontwarn androidx.compose.**

# --- release 去 verbose/debug 日志：Log.v/Log.d 调用点整体删除（含参数
# 求值）。
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# --- 源码文件名/行号：保留行号让崩溃堆栈可定位（mapping 不公开时
# 行号本身不泄露逻辑），去掉源文件名减小信息面。
-keepattributes LineNumberTable
-renamesourcefileattribute SourceFile

# --- 序列化 DTO 全域 keep（2026-12-12 release 排查补） ----------
# ---原规则只整包 keep network.model/config。
-keep @kotlinx.serialization.Serializable class com.yieyu.** { *; }
-keep,includedescriptorclasses class com.yieyu.**$$serializer { *; }

# --- 敏感常量密钥半边：域层反射按类名取 native 半边，名字钉死 ---
-keep class com.yieyu.core.nativebridge.NativeSecurity { *; }
-keep class com.yieyu.core.nativebridge.NativeKeyShare { *; }

# --- decoy 假象保留：反编译呈现假旧接口，真值走多态生成器 ---
-keep class com.yieyu.core.domain.util.LegacyApiEndpoints { *; }
