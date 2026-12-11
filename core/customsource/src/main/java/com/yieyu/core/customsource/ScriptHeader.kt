package com.yieyu.core.customsource

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * 脚本导入前的纯文本处理：解包、限长、读头注释元信息。
 *
 * 落雪脚本的公开格式：文件头一段块注释写 @name/@description/@version/
 * @author/@homepage；正文是普通 JS，靠全局 lx 对象与宿主通信。
 * 另有社区常见的 gz_ 前缀压缩形态（base64 的 gzip），导入时在这里解开，
 * 之后存的永远是明文——用户能审查自己导入了什么，不存黑盒。
 */
object ScriptHeader {

    private val FIELD = Regex("""@(\w+)\s+([^\r\n*]+)""")

    /**
     * 导入字节 → 文本（文件/链接两条路共用）：按 BOM 认 UTF-16LE/BE 与
     * UTF-8，无 BOM 先严格 UTF-8、失败再 GB18030 兜底。社区脚本文件
     * 有 Windows 记事本存的 UTF-16、也有 GBK 存的中文注释；以前一律
     * 按 UTF-8 宽容解码，坏字节被替换成 � 后只剩一句莫名其妙的语法
     * 错误，用户根本看不出是编码问题。两种都解不开才报错并点名编码。
     */
    fun decodeImportedBytes(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return String(bytes, Charsets.UTF_16LE)
            if (b0 == 0xFE && b1 == 0xFF) return String(bytes, Charsets.UTF_16BE)
        }
        val utf8 = decodeStrict(bytes, Charsets.UTF_8)
        if (utf8 != null) return utf8
        // GB18030 是 GBK/GB2312 的超集，Android ICU 与桌面 JVM 都提供
        val gb = runCatching { Charset.forName("GB18030") }.getOrNull()
            ?.let { decodeStrict(bytes, it) }
        if (gb != null) return gb
        throw CustomSourceException(
            "脚本文件编码解不开（不是 UTF-8 / UTF-16 / GBK 文本），请另存为 UTF-8 后再导入",
        )
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? = try {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        null
    }

    /** 导入文本 → 明文脚本；超限/解包失败抛 [CustomSourceException]（文案给用户看） */
    fun normalizeImported(raw: String): String {
        // BOM 可能在空白之后（UTF-16 解码、编辑器拼接都会），连同空白一起剥；
        // shebang 行（#!…）不是 JS，个别 .js 文件带它，剥掉再进引擎
        var text = raw.trim { it.isWhitespace() || it == '\uFEFF' }
        if (text.startsWith("#!")) {
            text = text.substringAfter('\n', "").trim { it.isWhitespace() || it == '\uFEFF' }
        }
        if (text.isEmpty()) throw CustomSourceException("脚本内容是空的")
        val script = if (text.startsWith("gz_")) decodeGz(text.removePrefix("gz_")) else text
        val bytes = script.toByteArray(Charsets.UTF_8).size
        if (bytes > SandboxLimits.MAX_SCRIPT_BYTES) {
            throw CustomSourceException(
                "脚本太大（${bytes / 1024}KB，上限 ${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB）",
            )
        }
        return script
    }

    private fun decodeGz(base64: String): String {
        val compressed = try {
            Base64.getMimeDecoder().decode(base64.trim())
        } catch (e: IllegalArgumentException) {
            throw CustomSourceException("gz_ 压缩脚本的 base64 解不开，内容可能已损坏")
        }
        return try {
            GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
                // 限长读：压缩包能膨胀出任意大文本，不能先全读进内存再判大小
                val buffer = ByteArray(64 * 1024)
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > SandboxLimits.MAX_SCRIPT_BYTES) {
                        throw CustomSourceException(
                            "脚本解压后太大（上限 ${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB）",
                        )
                    }
                }
                out.toString(Charsets.UTF_8.name())
            }
        } catch (e: CustomSourceException) {
            throw e
        } catch (e: Exception) {
            throw CustomSourceException("gz_ 压缩脚本解不开：${e.message ?: "格式不对"}")
        }
    }

    /** 读头注释元信息；没有 @name 时用调用方给的兜底名（文件名/链接尾巴） */
    fun parseMeta(script: String, fallbackName: String): ScriptMeta {
        // 只看文件头块注释，避免把正文里 @version 之类的字符串当元信息；
        // 头部可能先有一段许可证注释再跟 @name 头，取第一段带 @name 的，
        // 没有就退回第一段（其余字段仍可能在里面）
        val head = script.take(8192)
        val comments = Regex("""/\*[\s\S]*?\*/""").findAll(head).map { it.value }.toList()
        val comment = comments.firstOrNull { it.contains("@name") }
            ?: comments.firstOrNull().orEmpty()
        val fields = FIELD.findAll(comment).associate { match ->
            match.groupValues[1].lowercase() to match.groupValues[2].trim().trimEnd('*').trim()
        }
        return ScriptMeta(
            name = fields["name"]?.takeIf { it.isNotBlank() } ?: fallbackName.ifBlank { "未命名音源" },
            description = fields["description"].orEmpty(),
            version = fields["version"].orEmpty(),
            author = fields["author"].orEmpty(),
            homepage = fields["homepage"].orEmpty(),
        )
    }
}
