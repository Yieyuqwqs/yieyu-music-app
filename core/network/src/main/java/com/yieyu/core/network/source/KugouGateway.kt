package com.yieyu.core.network.source

import com.yieyu.core.domain.util.ObfuscatedStrings
import java.security.MessageDigest
import java.util.UUID

/**
 * 酷狗 gateway 签名（appid=1005 安卓端公开协议）。
 *
 * 实测（2026-12-11 匿名）：`gateway.kugou.com/v7/get_all_list` 与
 * `/v4/get_list_all_file` 带 `x-router: cloudlist.service.kugou.com`
 * 时端点存在，匿名 userid=0 回 error_code=20010（与扫码登录同码，
 * 签名/风控拦截）；带真实 userid+token 后能否过，待真机验证。
 * 失败时把 error_code 如实给用户，不假装拉到了。
 *
 * salt 是酷狗安卓客户端的公开签名盐（非用户凭据、非他人 API key），
 * userid/token 只从本机加密存储读、只发往 gateway.kugou.com。
 */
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
        return "https://gateway.kugou.com$path?$query"
    }

    val HEADERS: Map<String, String> = mapOf("x-router" to "cloudlist.service.kugou.com")

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
}
