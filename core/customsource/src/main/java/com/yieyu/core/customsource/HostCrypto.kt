package com.yieyu.core.customsource

import com.yieyu.core.domain.util.TextScan
import com.yieyu.core.domain.util.asBit
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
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
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** lx.utils 的宿主实现：crypto / buffer / zlib。这些是落雪脚本的公开工具面（签名、加密参数、
 * 解压响应都要用），全部是纯计算、不碰任何宿主状态，所以可以安全地给。 */
object HostCrypto {

    /** AES 方向表：下标 = encrypt.asBit()（0 解密 / 1 加密） */
    private val AES_OPS = listOf(
        "解密" to Cipher.DECRYPT_MODE,
        "加密" to Cipher.ENCRYPT_MODE,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    /** 桥接请求文本上限：合法请求最大是 1MB 字节的 base64（约 1.4MB）或 1MB 文本（含 JSON 转义膨胀），
     * 8MB 之外必是脚本在灌数据，先于 JSON 解析拦下，不让宿主替它分配几十 MB 字符串。 */
    private const val MAX_REQUEST_CHARS = 8 * 1024 * 1024

    /** 入口：JSON 请求 → JSON 响应；失败抛 [CustomSourceException]，shim 转成 JS Error */
    fun handle(requestJson: String): String {
        requestJson.length.takeIf { it > MAX_REQUEST_CHARS }?.let {
            throw CustomSourceException("工具调用参数太大（上限 ${SandboxLimits.MAX_UTIL_BYTES / 1024}KB 数据）")
        }
        val req = runCatching { json.parseToJsonElement(requestJson) as JsonObject }
            .getOrElse { throw CustomSourceException("工具调用参数不是合法 JSON") }
        val op = req.str("op") ?: throw CustomSourceException("工具调用缺少 op")
        val result = when (op) {
            "md5" -> buildJsonObject {
                // 文本与字节两种入参都认：脚本对 Buffer 求 md5 时 shim 传 dataB64，
                // 以前会被 String(buffer) 成逗号数字串，摘要全错还不报错
                val hex = req.str("dataB64")
                    ?.let { md5Bytes(req.bytes("dataB64")) }
                    ?: md5(req.str("text").orEmpty())
                put("hex", hex)
            }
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
                // 16.5 / NaN 这类长度以前被 intOrNull 吞成 0，脚本拿到空
                // 字节还以为成功；长度必须是整数且在限额内，否则点名报错
                val sizeValue = (req["size"] as? JsonPrimitive)?.doubleOrNull
                    ?.takeIf {
                        it % 1.0 == 0.0 && it >= 0 &&
                            it <= SandboxLimits.MAX_UTIL_BYTES
                    } ?: throw CustomSourceException(
                        "randomBytes 长度不合法或超出沙箱上限",
                    )
                put("dataB64", b64(ByteArray(sizeValue.toInt()).also { random.nextBytes(it) }))
            }
            "zlibInflate" -> buildJsonObject { put("dataB64", b64(inflate(req.bytes("dataB64")))) }
            "zlibDeflate" -> buildJsonObject { put("dataB64", b64(deflate(req.bytes("dataB64")))) }
            "bufferFrom" -> buildJsonObject {
                put("dataB64", b64(bufferFrom(req.str("text").orEmpty(), req.str("encoding"))))
            }
            "bufferToString" -> buildJsonObject {
                put("text", bufferToString(req.bytes("dataB64"), req.str("encoding")))
            }
            else -> throw CustomSourceException("沙箱不支持的工具操作：${op.take(64)}")
        }
        return result.toString()
    }

    fun md5(text: String): String = md5Bytes(text.toByteArray(Charsets.UTF_8))

    fun md5Bytes(data: ByteArray): String {
        checkSize(data.size)
        return MessageDigest.getInstance("MD5")
            .digest(data)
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
        parts.takeUnless { it.size == 3 && it[0] == "aes" }?.let {
            throw CustomSourceException("不支持的 AES 模式：${mode.take(64)}")
        }
        val cipherMode = when (parts[2]) {
            "cbc" -> "CBC"
            "ecb" -> "ECB"
            else -> throw CustomSourceException("不支持的 AES 模式：${mode.take(64)}")
        }
        // 密钥长度必须与模式声明的位数一致：aes-128 配 32 字节密钥在落雪桌面端（Node）直接报错，
        // 这里以前默默按 AES-256 算，密文与服务端对不上还查不出原因
        val expectedKeyBytes = when (parts[1]) {
            "128" -> 16
            "192" -> 24
            "256" -> 32
            else -> throw CustomSourceException("不支持的 AES 模式：${mode.take(64)}")
        }
        key.size.takeIf { it != expectedKeyBytes }?.let {
            throw CustomSourceException(
                "AES-${parts[1]} 密钥必须是 $expectedKeyBytes 字节（实际 ${key.size} 字节）",
            )
        }
        val (opName, cipherOp) = AES_OPS[encrypt.asBit()]
        return try {
            val cipher = Cipher.getInstance("AES/$cipherMode/PKCS5Padding")
            val keySpec = SecretKeySpec(key, "AES")
            when (cipherMode) {
                "CBC" -> {
                    iv.size.takeIf { it != 16 }?.let {
                        throw CustomSourceException("AES-CBC 的 IV 必须是 16 字节")
                    }
                    cipher.init(cipherOp, keySpec, IvParameterSpec(iv))
                }
                else -> cipher.init(cipherOp, keySpec)
            }
            cipher.doFinal(data)
        } catch (e: CustomSourceException) {
            throw e
        } catch (e: Exception) {
            throw CustomSourceException("AES $opName 失败：${e.message ?: "参数不对"}")
        }
    }

    /** RSA 公钥加密（PKCS#1 v1.5）。 */
    fun rsaEncrypt(data: ByteArray, key: String): ByteArray {
        checkSize(data.size)
        val keyBytes = decodeBase64Lenient(
            stripPemArmor(stripPemArmor(key, "-----BEGIN "), "-----END ")
                .trim(),
        ) ?: throw CustomSourceException("RSA 公钥不是合法的 PEM/base64")
        val publicKey = parseRsaPublicKey(keyBytes)
            ?: throw CustomSourceException("RSA 公钥解析失败：不是 X.509 或 PKCS#1 公钥")
        // PKCS#1 v1.5 明文上限是模数字节数 - 11，超了点名而不是抛 provider 裸错
        val modulusBytes = (publicKey.modulus.bitLength() + 7) / 8
        data.size.takeIf { it > modulusBytes - 11 }?.let {
            throw CustomSourceException(
                "RSA 明文太长（${data.size} 字节，${modulusBytes * 8} 位密钥上限 ${modulusBytes - 11} 字节）",
            )
        }
        return try {
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, publicKey)
            cipher.doFinal(data)
        } catch (e: Exception) {
            throw CustomSourceException("RSA 加密失败：${e.message ?: "密钥或数据不对"}")
        }
    }

    private fun parseRsaPublicKey(keyBytes: ByteArray): RSAPublicKey? {
        runCatching {
            KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(keyBytes)) as RSAPublicKey
        }.getOrNull()?.let { return it }
        // PKCS#1 RSAPublicKey ::= SEQUENCE { modulus INTEGER, publicExponent INTEGER }
        val reader = DerReader(keyBytes)
        val sequence = reader.readSequence() ?: return null
        val modulus = sequence.readInteger() ?: return null
        val exponent = sequence.readInteger() ?: return null
        (sequence.exhausted() && reader.exhausted()).takeIf { it } ?: return null
        return runCatching {
            KeyFactory.getInstance("RSA")
                .generatePublic(RSAPublicKeySpec(modulus, exponent)) as RSAPublicKey
        }.getOrNull()
    }

    /** 只够读 RSAPublicKey 的极简 DER 读取器（长度短/长形态都认） */
    private class DerReader(private val bytes: ByteArray) {
        private var pos = 0

        fun exhausted(): Boolean = pos == bytes.size

        fun readSequence(): DerReader? {
            val content = readTlv(0x30) ?: return null
            return DerReader(content)
        }

        fun readInteger(): BigInteger? {
            val content = readTlv(0x02)?.takeIf { it.isNotEmpty() } ?: return null
            val value = BigInteger(content)
            return value.takeIf { it.signum() > 0 }
        }

        private fun readTlv(tag: Int): ByteArray? {
            (pos + 2 <= bytes.size && (bytes[pos].toInt() and 0xFF) == tag)
                .takeIf { it } ?: return null
            pos++
            val firstLength = bytes[pos].toInt() and 0xFF
            pos++
            val length: Int = firstLength.takeIf { it < 0x80 } ?: run {
                val lengthBytes = firstLength and 0x7F
                lengthBytes.takeIf {
                    it in 1..4 && pos + it <= bytes.size
                } ?: return null
                (0 until lengthBytes).fold(0) { value, _ ->
                    ((value shl 8) or (bytes[pos].toInt() and 0xFF))
                        .also { pos++ }
                }
            }
            (length >= 0 && pos + length <= bytes.size).takeIf { it }
                ?: return null
            val content = bytes.copyOfRange(pos, pos + length)
            pos += length
            return content
        }
    }

    /** zlib 解压；先按带 zlib 头试，失败再按 raw deflate 试（两种形态脚本都可能给）。 */
    fun inflate(data: ByteArray): ByteArray {
        checkSize(data.size)
        for (nowrap in listOf(false, true)) {
            val inflater = Inflater(nowrap)
            try {
                inflater.setInput(data)
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                // 读不出字节且缺输入/字典 = 这形态解不下去，停循环换下一种形态试
                var stalled = false
                while (!inflater.finished() && !stalled) {
                    val read = inflater.inflate(buffer)
                    read.takeIf { it > 0 }?.let {
                        out.write(buffer, 0, it)
                        checkSize(out.size())
                    } ?: run {
                        stalled = inflater.needsInput() || inflater.needsDictionary()
                    }
                }
                inflater.finished().takeIf { it }?.let { return out.toByteArray() }
            } catch (e: CustomSourceException) {
                throw e
            } catch (e: Exception) {
                // 换下一种形态再试
            } finally {
                inflater.end()
            }
        }
        throw CustomSourceException("zlib 解压失败：数据不是合法的 zlib/deflate 流（或已被截断）")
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
                checkSize(out.size())
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    fun bufferFrom(text: String, encoding: String?): ByteArray {
        val bytes = when (normalizeEncoding(encoding)) {
            "base64" -> decodeBase64Lenient(text)
                ?: throw CustomSourceException("base64 解不开")
            "base64url" -> decodeBase64Lenient(text)
                ?: throw CustomSourceException("base64url 解不开")
            "hex" -> decodeHex(text)
            "binary" -> ByteArray(text.length) { text[it].code.toByte() }
            "ascii" -> ByteArray(text.length) { (text[it].code and 0xFF).toByte() }
            "utf16le" -> text.toByteArray(Charsets.UTF_16LE)
            else -> text.toByteArray(Charsets.UTF_8)
        }
        checkSize(bytes.size)
        return bytes
    }

    fun bufferToString(data: ByteArray, encoding: String?): String {
        checkSize(data.size)
        return when (normalizeEncoding(encoding)) {
            "base64" -> b64(data)
            "base64url" -> Base64.getUrlEncoder().withoutPadding().encodeToString(data)
            "hex" -> data.joinToString("") { "%02x".format(it) }
            "binary" -> String(CharArray(data.size) { (data[it].toInt() and 0xFF).toChar() })
            // Node 的 ascii 解码把高位掩掉，与 Buffer 行为一致
            "ascii" -> String(CharArray(data.size) { (data[it].toInt() and 0x7F).toChar() })
            "utf16le" -> String(data, Charsets.UTF_16LE)
            else -> String(data, Charsets.UTF_8)
        }
    }

    /** 编码名归一。认不出的编码以前默默按 utf-8 算，字节全错还不报错（base64url / utf16le 都中招）；
     * 现在支持常用别名，未知直接点名。 */
    private fun normalizeEncoding(encoding: String?): String =
        when (encoding?.trim()?.lowercase()) {
            null, "", "utf-8", "utf8" -> "utf-8"
            "base64" -> "base64"
            "base64url" -> "base64url"
            "hex" -> "hex"
            "binary", "latin1" -> "binary"
            "ascii" -> "ascii"
            "utf16le", "utf-16le", "ucs2", "ucs-2" -> "utf16le"
            else -> throw CustomSourceException("沙箱不支持的 buffer 编码：${encoding.take(64)}")
        }

    /** Node 的 hex 解码是宽容的：奇数长度截掉末位、遇到非法字符对就停。脚本按 Node 行为写（比如拼签名时截断），
     * 严格报错只会误杀。 */
    private fun decodeHex(text: String): ByteArray =
        text.trim().chunked(2)
            .takeWhile { it.length == 2 }
            .map {
                Character.digit(it[0], 16) to Character.digit(it[1], 16)
            }
            .takeWhile { (hi, lo) -> hi >= 0 && lo >= 0 }
            .map { (hi, lo) -> ((hi shl 4) or lo).toByte() }
            .toByteArray()

    /** 宽容 base64：容忍缺填充、urlsafe 字母表与空白（Node Buffer 同样宽容）。完全解不开
     * 返回 null 由调用方点名。 */
    private fun decodeBase64Lenient(text: String): ByteArray? {
        val clean = text.filter { !it.isWhitespace() }
            .replace('-', '+').replace('_', '/')
        // 空串补齐后仍是空串，解码自然得空字节数组，不必单设分叉
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return runCatching { Base64.getMimeDecoder().decode(padded) }.getOrNull()
    }

    private fun checkSize(size: Int) {
        size.takeIf { it > SandboxLimits.MAX_UTIL_BYTES }?.let {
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
        val bytes = decodeBase64Lenient(text)
            ?: throw CustomSourceException("工具参数 $key 的 base64 解不开")
        checkSize(bytes.size)
        return bytes
    }
}

/** 剥 PEM 头尾行：标记后非连字符段再到 -----，逐处剥（与原替换同口径） */
private fun stripPemArmor(key: String, marker: String): String =
    TextScan.splice(key) { index ->
        val labelStart = index + marker.length
        val labelEnd = TextScan.runEnd(key, labelStart) { it != '-' }
        (labelEnd + 5 to "").takeIf {
            key.startsWith(marker, index) && labelEnd > labelStart &&
                key.startsWith("-----", labelEnd)
        }
    }
