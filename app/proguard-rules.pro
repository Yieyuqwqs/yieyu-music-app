# Retrofit / OkHttp / kotlinx.serialization 基础规则
-keepattributes Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations, AnnotationDefault
-keepclassmembers,allowobfuscation interface * { @retrofit2.http.* <methods>; }
-dontwarn okhttp3.**
-dontwarn retrofit2.**
-dontwarn org.jetbrains.annotations.**
-keep,includedescriptorclasses class com.yieyu.**$$serializer { *; }
-keepclassmembers class com.yieyu.** { *** Companion; }
-keepclasseswithmembers class com.yieyu.** { kotlinx.serialization.KSerializer serializer(...); }
