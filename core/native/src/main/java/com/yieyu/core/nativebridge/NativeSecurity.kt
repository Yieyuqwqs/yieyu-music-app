package com.yieyu.core.nativebridge

import com.yieyu.core.domain.util.ObfuscatedStrings
import java.io.File

/** 防泄露的 native 出口（C++：cpp/security_jni.cpp）。 */
object NativeSecurity {
    init { NativeBindTable.ensure() }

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

    /** 敏感常量解密：密文字节进、明文出，密钥与算法不出 .so。 */
    fun unseal(raw: ByteArray): String =
        nativeOrFallback({ nativeUnseal(raw) }) {
            throw IllegalStateException("解密入口不可用")
        }.decodeToString()

    /** hex 密文还原；native 不可用/失败时回退纯 Kotlin 同算法 */
    fun decode(hex: String, seed: Int = ObfuscatedStrings.seed): String =
        nativeOrFallback({ nativeDecode(hex, seed) }) {
            ObfuscatedStrings.decode(hex, seed)
        }

    /** TracerPid；读不到返回 0（当作没被跟踪，不误报） */
    fun tracerPid(): Int = nativeOrFallback({ nativeTracerPid() }) {
        runCatching {
            File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("TracerPid:") }
                    ?.substringAfter(':')?.trim()?.toIntOrNull()
            } ?: 0
        }.getOrDefault(0)
    }

    /** 注入特征位掩码（[INJECT_FRIDA] 等）；读不到返回 0 */
    fun injectionMask(): Int = nativeOrFallback({ nativeInjectionMask() }) {
        val maps = runCatching { File("/proc/self/maps").readText().lowercase() }
            .getOrDefault("")
        maskOf(maps)
    }

    /** native 优先骨架：so 不可用/缺符号（LinkageError）/返回 null 时落 Kotlin 同算法回退 */
    private inline fun <T> nativeOrFallback(native: () -> T?, fallback: () -> T): T =
        isAvailable.takeIf { it }?.let {
            try {
                native()
            } catch (e: LinkageError) {
                null
            }
        } ?: fallback()

    /** maps 文本（已小写）→ 特征位。纯函数，与 C++ 侧关键词保持一致 */
    internal fun maskOf(mapsLowercase: String): Int =
        INJECT_SIGNATURES
            .filter { (keywords, _) -> keywords.any { it in mapsLowercase } }
            .fold(0) { mask, (_, bit) -> mask or bit }

    /** 注入特征表：关键词组 → 特征位，与 C++ 侧保持一致 */
    private val INJECT_SIGNATURES: List<Pair<List<String>, Int>> = listOf(
        listOf("frida", "gum-js") to INJECT_FRIDA,
        listOf("xposed", "lsposed") to INJECT_XPOSED,
        listOf("substrate", "cydia") to INJECT_SUBSTRATE,
    )

    private external fun nativeUnseal(raw: ByteArray): ByteArray?
    private external fun nativeDecode(hex: String, seed: Int): String?
    private external fun nativeTracerPid(): Int
    private external fun nativeInjectionMask(): Int
}
