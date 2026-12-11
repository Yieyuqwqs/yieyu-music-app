# Retrofit / OkHttp / kotlinx.serialization 基础规则
-keepattributes Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations, AnnotationDefault
-keepclassmembers,allowobfuscation interface * { @retrofit2.http.* <methods>; }
-dontwarn okhttp3.**
-dontwarn retrofit2.**
-dontwarn org.jetbrains.annotations.**
-keep,includedescriptorclasses class com.yieyu.**$$serializer { *; }
-keepclassmembers class com.yieyu.** { *** Companion; }
-keepclasseswithmembers class com.yieyu.** { kotlinx.serialization.KSerializer serializer(...); }

# ============================================================================
# R8 规则（第 10 轮打开混淆时补的）
# ============================================================================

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

# --- Lyricon 协议（vendoring） ----------------------------------------------
# Song/ProviderInfo 是跨进程 Parcelable，中心服务按类名找 CREATOR；
# AIDL Stub/Proxy 的 descriptor 也是类名字符串。混淆改名即协议断裂，整包保留。
-keep class io.github.proify.lyricon.** { *; }
