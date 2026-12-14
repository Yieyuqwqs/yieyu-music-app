package com.yieyu.core.nativebridge

import com.yieyu.core.domain.util.ObfuscatedStrings
import java.io.File

/** 防泄露的 native 出口（C++：cpp/security_jni.cpp）。 */
object NativeSecurity {

    /** maps 特征位：Frida（frida/gum-js） */
    const val INJECT_FRIDA = 1

    /** maps 特征位：Xposed / LSPosed */
    const val INJECT_XPOSED = 2

    /** maps 特征位：Substrate / Cydia 注入 */
    const val INJECT_SUBSTRATE = 4

    private val isAvailable: Boolean = try {
        System.loadLibrary("yieyu_native")
        true
    } catch (t: Throwable) {
        // 类初始化期连 OOM 都只记降级：自检不该成为启动崩溃源
        false
    }

    /** hex 密文还原；native 不可用/失败时回退纯 Kotlin 同算法 */
    fun decode(hex: String, seed: Int = ObfuscatedStrings.seed): String {
        if (isAvailable) {
            try {
                nativeDecode(hex, seed)?.let { return it }
            } catch (e: LinkageError) {
                // 老 .so 缺符号：落到下面 Kotlin 回退
            }
        }
        return ObfuscatedStrings.decode(hex, seed)
    }

    /** TracerPid；读不到返回 0（当作没被跟踪，不误报） */
    fun tracerPid(): Int {
        if (isAvailable) {
            try {
                return nativeTracerPid()
            } catch (e: LinkageError) {
                // 落到 Kotlin 回退
            }
        }
        return runCatching {
            File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("TracerPid:") }
                    ?.substringAfter(':')?.trim()?.toIntOrNull()
            } ?: 0
        }.getOrDefault(0)
    }

    /** 注入特征位掩码（[INJECT_FRIDA] 等）；读不到返回 0 */
    fun injectionMask(): Int {
        if (isAvailable) {
            try {
                return nativeInjectionMask()
            } catch (e: LinkageError) {
                // 落到 Kotlin 回退
            }
        }
        val maps = runCatching { File("/proc/self/maps").readText().lowercase() }
            .getOrDefault("")
        return maskOf(maps)
    }

    /** maps 文本（已小写）→ 特征位。纯函数，与 C++ 侧关键词保持一致 */
    internal fun maskOf(mapsLowercase: String): Int {
        var mask = 0
        if ("frida" in mapsLowercase || "gum-js" in mapsLowercase) mask = mask or INJECT_FRIDA
        if ("xposed" in mapsLowercase || "lsposed" in mapsLowercase) mask = mask or INJECT_XPOSED
        if ("substrate" in mapsLowercase || "cydia" in mapsLowercase) mask = mask or INJECT_SUBSTRATE
        return mask
    }

    private external fun nativeDecode(hex: String, seed: Int): String?
    private external fun nativeTracerPid(): Int
    private external fun nativeInjectionMask(): Int
}
