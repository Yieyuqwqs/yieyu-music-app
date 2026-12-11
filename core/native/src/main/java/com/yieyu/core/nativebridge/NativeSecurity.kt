package com.yieyu.core.nativebridge

import com.yieyu.core.domain.util.ObfuscatedStrings
import java.io.File

/**
 * 防泄露的 native 出口（C++：cpp/security_jni.cpp）。
 *
 * 三件事，全部「真机走 native、拿不到 .so 就 Kotlin 同义回退」：
 *   1. [decode]：与 [ObfuscatedStrings] 逐字节同算法的还原。盐的
 *      实际使用在 core:network（不依赖 native 模块，JVM 单测要跑），
 *      走纯 Kotlin；这里这份供 app 层自检与将来敏感常量使用，
 *      价值是让静态分析 dex 的人看不到完整还原逻辑——仅此而已，
 *      不假装 .so 里就保密（见 ObfuscatedStrings 的诚实边界）。
 *   2. [tracerPid]：/proc/self/status 的 TracerPid，非 0 = 正被 ptrace。
 *   3. [injectionMask]：/proc/self/maps 特征扫描（Frida/Xposed 等）。
 *      放 native 是因为 maps 读取在 Kotlin 层太显眼、太好 hook 掉
 *      返回值；native 里同样能被 hook，只是多一层成本。
 *
 * 失败口径与 NativeAudioBridge 一致：加载/缺符号只降级不崩溃。
 * 检测结果的处置（降级凭据 vs 只记日志）在 app 层 TamperCheck，
 * 这里只报事实。
 */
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
