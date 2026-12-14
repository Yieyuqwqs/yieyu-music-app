package com.yieyu.core.domain.util

/** 敏感常量的运行时还原：密文以 hex 存、明文只在用时短暂出现。 */
object ObfuscatedStrings {

    // 种子两半：分开写只是不让单个常量直接等于种子，别指望更多
    private const val SEED_A = 0x5A3C91E7
    private const val SEED_B = 0x1F6D48B2

    /** 还原种子（供 native 侧传参，native 里不另存一份常量） */
    val seed: Int get() = SEED_A xor SEED_B

    /** hex 密文 → 明文。非法 hex 返回空串而不是抛：调用方拿空盐签名会被服务端拒绝并走既有回退，
     * 比启动期崩溃体面。 */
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
