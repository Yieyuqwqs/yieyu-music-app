package com.yieyu.core.customsource

import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * lx.utils 的宿主实现：crypto / buffer / zlib。
 *
 * 这些是落雪脚本的公开工具面（签名、加密参数、解压响应都要用），
 * 全部是纯计算、不碰任何宿主状态，所以可以安全地给。桥接统一走
 * JSON + base64，输入输出都限长；未知操作直接报错，不猜。
 */
object HostCrypto {

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    /** 入口：JSON 请求 → JSON 响应；失败抛 [CustomSourceException]，shim 转成 JS Error */
    fun handle(requestJson: String): String {
        val req = runCatching { json.parseToJsonElement(requestJson) as JsonObject }
            .getOrElse { throw CustomSourceException("工具调用参数不是合法 JSON") }
        val op = req.str("op") ?: throw CustomSourceException("工具调用缺少 op")
        val result = when (op) {
            "md5" -> buildJsonObject { put("hex", md5(req.str("text").orEmpty())) }
            "aesEncrypt" -> buildJsonObject {
                put(
                    "dataB64",
                    b64(
                        aesEncrypt(
                            data = req.bytes("dataB64"),
                            mode = req.str("mode").orEmpty(),
                            key = req.bytes("keyB64"),
                            iv = req.bytes("ivB64"),
                        ),
                    ),
                )
            }
            "aesDecrypt" -> buildJsonObject {
                put(
                    "dataB64",
                    b64(
                        aesDecrypt(
                            data = req.bytes("dataB64"),
                            mode = req.str("mode").orEmpty(),
                            key = req.bytes("keyB64"),
                            iv = req.bytes("ivB64"),
                        ),
                    ),
                )
            }
            "rsaEncrypt" -> buildJsonObject {
                put("dataB64", b64(rsaEncrypt(req.bytes("dataB64"), req.str("key").orEmpty())))
            }
            "randomBytes" -> buildJsonObject {
                val size = (req["size"] as? JsonPrimitive)?.intOrNull ?: 0
                if (size !in 0..SandboxLimits.MAX_UTIL_BYTES) {
                    throw CustomSourceException("randomBytes 长度超出沙箱上限")
                }
                put("dataB64", b64(ByteArray(size).also { random.nextBytes(it) }))
            }
            "zlibInflate" -> buildJsonObject { put("dataB64", b64(inflate(req.bytes("dataB64")))) }
            "zlibDeflate" -> buildJsonObject { put("dataB64", b64(deflate(req.bytes("dataB64")))) }
            "bufferFrom" -> buildJsonObject {
                put("dataB64", b64(bufferFrom(req.str("text").orEmpty(), req.str("encoding"))))
            }
            "bufferToString" -> buildJsonObject {
                put("text", bufferToString(req.bytes("dataB64"), req.str("encoding")))
            }
            else -> throw CustomSourceException("沙箱不支持的工具操作：$op")
        }
        return result.toString()
    }

    fun md5(text: String): String {
        checkSize(text.toByteArray(Charsets.UTF_8).size)
        return MessageDigest.getInstance("MD5")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** mode 形如 aes-128-cbc / aes-256-ecb（落雪约定）；填充 PKCS5 */
    fun aesEncrypt(data: ByteArray, mode: String, key: ByteArray, iv: ByteArray): ByteArray =
        aes(data, mode, key, iv, encrypt = true)

    /** 与 [aesEncrypt] 对称；官方工具面只有加密，个别脚本会调解密，一并给 */
    fun aesDecrypt(data: ByteArray, mode: String, key: ByteArray, iv: ByteArray): ByteArray =
        aes(data, mode, key, iv, encrypt = false)

    private fun aes(
        data: ByteArray,
        mode: String,
        key: ByteArray,
        iv: ByteArray,
        encrypt: Boolean,
    ): ByteArray {
        checkSize(data.size)
        val parts = mode.trim().lowercase().split("-")
        if (parts.size != 3 || parts[0] != "aes") {
            throw CustomSourceException("不支持的 AES 模式：$mode")
        }
        val cipherMode = when (parts[2]) {
            "cbc" -> "CBC"
            "ecb" -> "ECB"
            else -> throw CustomSourceException("不支持的 AES 模式：$mode")
        }
        if (key.size !in setOf(16, 24, 32)) {
            throw CustomSourceException("AES 密钥长度不对（${key.size} 字节）")
        }
        val opName = if (encrypt) "加密" else "解密"
        return try {
            val cipher = Cipher.getInstance("AES/$cipherMode/PKCS5Padding")
            val keySpec = SecretKeySpec(key, "AES")
            val cipherOp = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
            if (cipherMode == "CBC") {
                if (iv.size != 16) throw CustomSourceException("AES-CBC 的 IV 必须是 16 字节")
                cipher.init(cipherOp, keySpec, IvParameterSpec(iv))
            } else {
                cipher.init(cipherOp, keySpec)
            }
            cipher.doFinal(data)
        } catch (e: CustomSourceException) {
            throw e
        } catch (e: Exception) {
            throw CustomSourceException("AES $opName 失败：${e.message ?: "参数不对"}")
        }
    }

    /** RSA 公钥加密（PKCS#1 v1.5），key 是 PEM 或裸 base64 的 X.509 公钥 */
    fun rsaEncrypt(data: ByteArray, key: String): ByteArray {
        checkSize(data.size)
        val keyBytes = try {
            Base64.getMimeDecoder().decode(
                key.replace(Regex("-----BEGIN [^-]+-----"), "")
                    .replace(Regex("-----END [^-]+-----"), "")
                    .trim(),
            )
        } catch (e: IllegalArgumentException) {
            throw CustomSourceException("RSA 公钥不是合法的 PEM/base64")
        }
        return try {
            val publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(keyBytes))
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, publicKey)
            cipher.doFinal(data)
        } catch (e: Exception) {
            throw CustomSourceException("RSA 加密失败：${e.message ?: "密钥或数据不对"}")
        }
    }

    /** zlib 解压；先按带 zlib 头试，失败再按 raw deflate 试（两种形态脚本都可能给） */
    fun inflate(data: ByteArray): ByteArray {
        checkSize(data.size)
        for (nowrap in listOf(false, true)) {
            val inflater = Inflater(nowrap)
            try {
                inflater.setInput(data)
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (!inflater.finished()) {
                    val read = inflater.inflate(buffer)
                    if (read == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    } else {
                        out.write(buffer, 0, read)
                        checkSize(out.size())
                    }
                }
                if (out.size() > 0 || data.isEmpty()) return out.toByteArray()
            } catch (e: CustomSourceException) {
                throw e
            } catch (e: Exception) {
                // 换下一种形态再试
            } finally {
                inflater.end()
            }
        }
        throw CustomSourceException("zlib 解压失败：数据不是合法的 zlib/deflate 流")
    }

    fun deflate(data: ByteArray): ByteArray {
        checkSize(data.size)
        val deflater = Deflater()
        try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (!deflater.finished()) {
                val read = deflater.deflate(buffer)
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    fun bufferFrom(text: String, encoding: String?): ByteArray {
        val bytes = when (normalizeEncoding(encoding)) {
            "base64" -> runCatching { Base64.getMimeDecoder().decode(text) }
                .getOrElse { throw CustomSourceException("base64 解不开") }
            "hex" -> decodeHex(text)
            "binary" -> ByteArray(text.length) { text[it].code.toByte() }
            else -> text.toByteArray(Charsets.UTF_8)
        }
        checkSize(bytes.size)
        return bytes
    }

    fun bufferToString(data: ByteArray, encoding: String?): String {
        checkSize(data.size)
        return when (normalizeEncoding(encoding)) {
            "base64" -> b64(data)
            "hex" -> data.joinToString("") { "%02x".format(it) }
            "binary" -> String(CharArray(data.size) { (data[it].toInt() and 0xFF).toChar() })
            else -> String(data, Charsets.UTF_8)
        }
    }

    private fun normalizeEncoding(encoding: String?): String =
        when (encoding?.trim()?.lowercase()) {
            "base64" -> "base64"
            "hex" -> "hex"
            "binary", "latin1" -> "binary"
            else -> "utf-8"
        }

    private fun decodeHex(text: String): ByteArray {
        val clean = text.trim()
        if (clean.length % 2 != 0) throw CustomSourceException("hex 字符串长度必须是偶数")
        return ByteArray(clean.length / 2) { i ->
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) throw CustomSourceException("hex 字符串里有非法字符")
            ((hi shl 4) or lo).toByte()
        }
    }

    private fun checkSize(size: Int) {
        if (size > SandboxLimits.MAX_UTIL_BYTES) {
            throw CustomSourceException(
                "工具数据太大（上限 ${SandboxLimits.MAX_UTIL_BYTES / 1024}KB）",
            )
        }
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.bytes(key: String): ByteArray {
        val text = str(key) ?: return ByteArray(0)
        val bytes = runCatching { Base64.getMimeDecoder().decode(text) }
            .getOrElse { throw CustomSourceException("工具参数 $key 的 base64 解不开") }
        checkSize(bytes.size)
        return bytes
    }
}
