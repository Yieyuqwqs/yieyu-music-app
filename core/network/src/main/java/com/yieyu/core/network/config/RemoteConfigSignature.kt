package com.yieyu.core.network.config

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** 远程配置签名：配置能改解析地址与密钥，传输加密不够，内容本身要验签。
 * 私钥只在发布者手里，包内只有公钥；无签名或验签不过整份拒绝。 */
object RemoteConfigSignature {
    private const val PUBLIC_KEY =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEoszJoFmEBe59z3LUJBR5/2no6t3PSbP+ai3JM+Ps4Is1KaNpu3PwKFWyi0iBlB3kKacG4lxSuANwhxGP3R4X3w=="

    /** 待签原文：字段顺序固定，空值占位，平台名单排序后拼接。 */
    fun canonical(config: RemoteConfig): String = listOf(
        config.version.toString(),
        config.baseUrl.orEmpty(),
        config.apiKey.orEmpty(),
        config.searchEnabled.toString(),
        config.disabledSearchPlatforms.orEmpty().sorted().joinToString(","),
        config.note.orEmpty(),
        config.minQuality.orEmpty(),
    ).joinToString("\n")

    fun verify(config: RemoteConfig): Boolean = verify(config, PUBLIC_KEY)

    fun verify(config: RemoteConfig, publicKeyBase64: String): Boolean =
        runCatching {
            val key = KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64)),
            )
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(canonical(config).toByteArray(Charsets.UTF_8))
                verify(Base64.getDecoder().decode(config.signature.orEmpty()))
            }
        }.getOrDefault(false)
}
