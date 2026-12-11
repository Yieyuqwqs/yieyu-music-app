package com.yieyu.core.domain.util

/**
 * 敏感常量的运行时还原：密文以 hex 存、明文只在用时短暂出现。
 *
 * ## 诚实边界（先说清，免得自欺）
 * 客户端里没有秘密：算法与种子都在包里，决心足够的人跟一遍调用栈
 * 就能拿到明文（盐本来也是平台公开协议的一部分，抓包签名就能反推）。
 * 这层做的事只有一件：让 `strings dex | grep` 式的批量扒取拿不到
 * 明文，把破解成本从「一分钟脚本」抬到「真去读代码」。真正的保密线
 * 仍然是 RELEASE.md 那条：客户端不放用户凭据与私有密钥。
 *
 * ## 方案
 * xorshift32 密钥流逐字节 XOR，种子拆成两半异或拼回（单看任一半
 * 都不是种子）。同一算法有三处实现，必须逐字节一致，改一处改三处：
 *   1. 这里（纯 Kotlin，单测钉住测试向量，JVM/桌面可跑）；
 *   2. core:native 的 security_jni.cpp（真机上 TamperCheck 走它，
 *      让还原逻辑也有一份在 .so 里，静态分析 dex 看不全）；
 *   3. core:network 的 build.gradle.kts（构建期把注入的网关 API key
 *      编码成 hex 再进 BuildConfig，dex 里不落明文）。
 *
 * 平台接口路径（URL）不编码：它们是公开协议、抓包即见，编码只会
 * 让代码不可读且防不住任何人；只编码盐值这类「字符串本身即门票」
 * 的常量。
 */
object ObfuscatedStrings {

    // 种子两半：分开写只是不让单个常量直接等于种子，别指望更多
    private const val SEED_A = 0x5A3C91E7
    private const val SEED_B = 0x1F6D48B2

    /** 还原种子（供 native 侧传参，native 里不另存一份常量） */
    val seed: Int get() = SEED_A xor SEED_B

    /**
     * hex 密文 → 明文。非法 hex 返回空串而不是抛：调用方拿空盐签名
     * 会被服务端拒绝并走既有回退，比启动期崩溃体面。
     */
    fun decode(hex: String, seed: Int = this.seed): String {
        if (hex.length % 2 != 0) return ""
        var state = seed
        val bytes = ByteArray(hex.length / 2)
        for (i in bytes.indices) {
            val hi = hex[2 * i].digitToIntOrNull(16) ?: return ""
            val lo = hex[2 * i + 1].digitToIntOrNull(16) ?: return ""
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            bytes[i] = ((hi shl 4 or lo) xor (state ushr 24)).toByte()
        }
        return bytes.decodeToString()
    }

    /** 酷狗安卓端 gateway 签名盐（公开协议盐，非用户凭据） */
    val kugouAndroidSalt: String by lazy { decode("fe862105586a7b4ad14617c158c5d721e31ff220945409047c44") }

    /** 酷狗 Web 端 wwwapi / 扫码登录签名盐（公开协议盐，非用户凭据） */
    val kugouWebSalt: String by lazy { decode("ff991d1a04607f0ed24b099f2ee7b059b422f53bb0222f1a4f6c96474ba76b01") }
}
