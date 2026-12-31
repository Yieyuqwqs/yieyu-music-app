# R8 规则：只 keep 真入口（JNI 绑定/跨进程 Parcelable/序列化成员/枚举名），
# 不整包 keep——keep 得越多混淆越没意义（2026-12-15 夜雨门禁）。

-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,Exceptions
-keepattributes LineNumberTable
-renamesourcefileattribute SourceFile

# --- kotlinx.serialization：只保 Companion.serializer() 成员，类名/字段名可漂移
# （JSON 字段名是 SerialDescriptor 里的字符串常量，不靠反射字段名）。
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
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}

# --- JNI 动态绑定：唯一符号入口 NativeBind 钉死，其余 bridge 类走
# RegisterNatives（Class 对象传参），类名可漂移但 native 方法名必须原样：
# 注册表按原名匹配，allowobfuscation 会改名致全注册失败（#665 闪退实证）。
-keep class com.yieyu.core.nativebridge.NativeBind { *; }
-keepclassmembers class * {
    native <methods>;
}
# 注册表整类原子注册：任一 native 方法被 shrink 整类注册失败，
# bridge 类与方法防 shrink（类名仍可漂移）。
-keepclasseswithmembers,allowobfuscation class com.yieyu.core.nativebridge.** {
    native <methods>;
}

# --- 枚举：valueOf 按名字反序列化，保常量与 values/valueOf，类名可漂移。
-keepclassmembers enum * {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# --- Parcelable：CREATOR 按字段名反射查找；跨进程 Parcelable 类名是
# Parcel 里的字符串，中心服务按类名找 CREATOR，只钉 Lyricon 三个协议类。
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
-keep class io.github.proify.lyricon.provider.ProviderInfo { *; }
-keep class io.github.proify.lyricon.provider.ProviderLogo { *; }
-keep class io.github.proify.lyricon.provider.ProviderMetadata { *; }

# --- QuickJS 沙箱：native 按类名/方法名绑定，只保带 native 方法的类名
# 与回调接口成员；Unit 靠类名字符串识别。
-keepclasseswithmembernames class com.dokar.quickjs.** {
    native <methods>;
}
-keepclassmembers interface com.dokar.quickjs.** { *; }
-keep class kotlin.Unit { *; }
-dontwarn com.dokar.quickjs.**

# --- Hilt/Dagger：官方 AAR 自带 consumer rules。
-keep,allowobfuscation @interface dagger.hilt.EntryPoint
-keep,allowoptimization @interface dagger.hilt.EntryPoint
-dontwarn dagger.hilt.**
-dontwarn javax.inject.**

# --- Media3：AAR 自带 consumer rules。
-dontwarn androidx.media3.**
-dontwarn androidx.compose.**
# window-core 引用的厂商可选扩展类，运行时不存在走降级
-dontwarn androidx.window.extensions.**
-dontwarn okhttp3.**
-dontwarn org.jetbrains.annotations.**
-dontwarn kotlinx.serialization.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# --- ViewModel：SavedState 恢复可能反射构造器，只保构造器类名可漂移。
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}

# --- decoy 假旧接口：保成员呈现假象，类名走字典漂移伪装业务类。
-keepclassmembers class com.yieyu.core.domain.util.LegacyApiEndpoints { *; }

# --- release 去 verbose/debug 日志。
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# --- 原默认文件逐项搬入（不用默认文件的原因见 app/build.gradle.kts） ---
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}
-keepclassmembers class * extends android.view.View {
    <init>(android.content.Context);
    <init>(android.content.Context, android.util.AttributeSet);
    <init>(android.content.Context, android.util.AttributeSet, int);
}
-dontwarn android.**
-dontwarn java.**
