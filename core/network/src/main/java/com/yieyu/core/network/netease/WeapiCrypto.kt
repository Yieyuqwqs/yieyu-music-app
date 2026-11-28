package com.yieyu.core.network.netease

import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * 网易云 weapi 加密（纯 Kotlin，无 JS 引擎）：
 * 1. 正文用固定 key 做 AES-CBC，再随机 16 位 secretKey 做一次 AES-CBC；
 * 2. secretKey 反转后用 RSA 公钥加密得到 encSecKey。
 */
object WeapiCrypto {

    private const val PRESET_KEY = "0CoJUm6Qyw8W8jud"
    private const val IV = "0102030405060708"
    private const val BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private const val PUBLIC_KEY =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDgtQn2JZ34ZC28NWYpAUd98iZ37BUrX/aKzmFbt7cl" +
            "FSs6sXqHauqKWqdtLkF2KexO40H1YTX8z2lSgBBOAxLsvaklV8k4cBFK9snQXE9/DDaFt6Rr7iVZMldc" +
            "zhC0JNgTz+SHXT6CBHuX3e9SdB1Ua44oncaTWz7OBGLbCiK45wIDAQAB"

    /** @return params（含 URL 编码） to encSecKey */
    fun encrypt(text: String): Pair<String, String> {
        val secretKey = randomSecretKey()
        val once = aesBase64(text, PRESET_KEY)
        val params = aesBase64(once, secretKey)
        val encSecKey = rsaHex(secretKey.reversed())
        return params to encSecKey
    }

    private fun randomSecretKey(): String =
        (1..16).map { BASE62[Random.nextInt(BASE62.length)] }.joinToString("")

    private fun aesBase64(plain: String, key: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(), "AES"),
            IvParameterSpec(IV.toByteArray()),
        )
        return Base64.encodeToString(cipher.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    private fun rsaHex(reversedSecret: String): String {
        val keyBytes = Base64.decode(PUBLIC_KEY, Base64.DEFAULT)
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(keyBytes))

        val block = ByteArray(128)
        Random.nextBytes(block) // 后段随机填充
        val secretBytes = reversedSecret.toByteArray()
        secretBytes.copyInto(block, 0, 0, minOf(secretBytes.size, block.size))

        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        return cipher.doFinal(block).joinToString("") { "%02x".format(it) }
    }
}
