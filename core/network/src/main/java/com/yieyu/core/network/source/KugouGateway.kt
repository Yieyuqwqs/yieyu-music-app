package com.yieyu.core.network.source

import com.yieyu.core.domain.util.ObfuscatedStrings
import com.yieyu.core.domain.util.SensitiveStrings
import java.security.MessageDigest
import java.util.UUID

/** 酷狗 gateway 签名（appid=1005 安卓端公开协议）。 */
internal object KugouGateway {

    // 盐不明文进 dex：密文与还原见 ObfuscatedStrings（公开协议盐，只抬扒取成本）
    private val SALT: String get() = ObfuscatedStrings.kugouAndroidSalt

    /** 签名后的完整 URL（params 含 userid/token 时只进 query 发往酷狗自有域名） */
    fun signedUrl(path: String, userid: String, token: String, extra: Map<String, String> = emptyMap()): String {
        val mid = md5Hex(UUID.randomUUID().toString())
        val params = linkedMapOf(
            "appid" to "1005",
            "clientver" to "11436",
            "clienttime" to (System.currentTimeMillis() / 1000).toString(),
            "dfid" to "-",
            "mid" to mid,
            "uuid" to "-",
            "userid" to userid,
            "token" to token,
        ) + extra
        val signature = md5Hex(
            SALT + params.entries.sortedBy { it.key }
                .joinToString("") { "${it.key}=${it.value}" } + SALT,
        )
        val query = (params + ("signature" to signature)).entries.joinToString("&") {
            "${it.key}=${PlatformHttp.encode(it.value)}"
        }
        return "${SensitiveStrings.gatewayKugou}$path?$query"
    }

    val HEADERS: Map<String, String> = mapOf(SensitiveStrings.kugouRouterHeader to SensitiveStrings.kugouCloudlistHost)

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
}
