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
    private val KNOWN_FIELDS = setOf("name", "description", "version", "author", "homepage")

    /** 元信息字段落盘/UI 上限：头注释也是不可信输入，8KB 的 @name 不能原样进卡片 */
    private val FIELD_CAPS = mapOf(
        "name" to 120, "description" to 500, "version" to 64,
        "author" to 120, "homepage" to 500,
    )

    /**
     * 导入字节 → 文本（文件/链接两条路共用）：按 BOM 认 UTF-16LE/BE 与
     * UTF-8，无 BOM 先严格 UTF-8、失败再 GB18030 兜底。社区脚本文件
     * 有 Windows 记事本存的 UTF-16、也有 GBK 存的中文注释；以前一律
     * 按 UTF-8 宽容解码，坏字节被替换成 � 后只剩一句莫名其妙的语法
     * 错误，用户根本看不出是编码问题。两种都解不开才报错并点名编码。
     */
    fun decodeImportedBytes(bytes: ByteArray): String {
        if (bytes.size > SandboxLimits.MAX_IMPORTED_BYTES) {
            throw CustomSourceException(
                "脚本文件太大（${bytes.size / 1024}KB，上限 " +
                    "${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB）",
            )
        }
        if (bytes.size >= 4) {
            val head = bytes.take(4).map { it.toInt() and 0xFF }
            // UTF-32 的 BOM 前两字节与 UTF-16 相同，不先认出来会被当
            // UTF-16 解出一堆空字节，最后只报一句看不懂的语法错误
            if (head == listOf(0xFF, 0xFE, 0x00, 0x00) ||
                head == listOf(0x00, 0x00, 0xFE, 0xFF)
            ) {
                throw CustomSourceException(
                    "脚本文件是 UTF-32 编码，请另存为 UTF-8 后再导入",
                )
            }
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val bomCharset = when {
                b0 == 0xFF && b1 == 0xFE -> Charsets.UTF_16LE
                b0 == 0xFE && b1 == 0xFF -> Charsets.UTF_16BE
                else -> null
            }
            if (bomCharset != null) {
                // 严格解码：截断的 UTF-16（奇数字节/孤代理）以前被宽容
                // 解码替换成 � 后进引擎报语法错误，看不出是文件坏了
                return decodeStrict(bytes, bomCharset) ?: throw encodingError()
            }
        }
        // 合法 JS 源码不含空字节。带空字节又没有 BOM，基本是没带 BOM
        // 的 UTF-16：ASCII 字符的 UTF-16LE 字节恰好是合法 UTF-8，
        // 严格 UTF-8 也会「成功」解出一串带空字节的文本，必须先认它。
        if (bytes.any { it == 0.toByte() }) {
            return decodeUtf16WithoutBom(bytes) ?: throw encodingError()
        }
        val utf8 = decodeStrict(bytes, Charsets.UTF_8)
        if (utf8 != null) return utf8
        // GB18030 是 GBK/GB2312 的超集，Android ICU 与桌面 JVM 都提供
        val gb = runCatching { Charset.forName("GB18030") }.getOrNull()
            ?.let { decodeStrict(bytes, it) }
        if (gb != null && '\u0000' !in gb) return gb
        throw encodingError()
    }

    private fun encodingError() = CustomSourceException(
        "脚本文件编码解不开（不是 UTF-8 / UTF-16 / GBK 文本），请另存为 UTF-8 后再导入",
    )

    /**
     * 无 BOM 的 UTF-16：空字节落在奇数位是 LE、偶数位是 BE
     * （ASCII 字符的高字节为 0）。两种都试着严格解，只接受解出
     * 不带空字符的那种；都不行返回 null 交给调用方点名编码。
     */
    private fun decodeUtf16WithoutBom(bytes: ByteArray): String? {
        if (bytes.size % 2 != 0) return null
        var leScore = 0
        var beScore = 0
        var i = 0
        while (i + 1 < bytes.size) {
            val lo = bytes[i]
            val hi = bytes[i + 1]
            if (hi == 0.toByte() && lo != 0.toByte()) leScore++
            if (lo == 0.toByte() && hi != 0.toByte()) beScore++
            i += 2
        }
        // 只试空字节格局指向的那一种字节序：两种都试时，纯二进制
        // 在错误字节序下也能严格解成无控制字符的怪字被放行
        // （00 9F FF 01 按 BE 是控制字符、按 LE 却「合法」）。
        val candidates = when {
            leScore > beScore -> listOf(Charsets.UTF_16LE)
            beScore > leScore -> listOf(Charsets.UTF_16BE)
            else -> listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)
        }
        return candidates.firstNotNullOfOrNull { charset ->
            decodeStrict(bytes, charset)?.takeIf { text ->
                // 纯二进制也能「严格解」成一串无空字符的怪字（如
                // 00 9F FF 01 → U+009F U+FF01）：真脚本不会带
                // 控制字符（制表/回车/换行除外），带了就不是 UTF-16 文本
                '\u0000' !in text && text.none {
                    it.isISOControl() && it != '\t' && it != '\r' && it != '\n'
                }
            }
        }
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
        // 先按原文长度拦：粘贴几十 MB 文本时，trim/解码的拷贝在判
        // 大小之前就先把内存吃满了
        if (raw.length > SandboxLimits.MAX_IMPORTED_CHARS) {
            throw CustomSourceException(
                "脚本太大（约 ${raw.length / 1024}K 字符，上限 " +
                    "${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB）",
            )
        }
        // BOM 可能在空白之后（UTF-16 解码、编辑器拼接都会），连同空白一起剥；
        // shebang 行（#!…）不是 JS，个别 .js 文件带它，剥掉再进引擎
        var text = raw.trim { it.isWhitespace() || it == '\uFEFF' }
        if (text.startsWith("#!")) {
            text = text.substringAfter('\n', "").trim { it.isWhitespace() || it == '\uFEFF' }
        }
        if (text.isEmpty()) throw CustomSourceException("脚本内容是空的")
        val script = if (text.startsWith("gz_")) decodeGz(text.removePrefix("gz_")) else text
        if ('\u0000' in script) {
            throw CustomSourceException(
                "脚本里混有空字节，看起来不是纯文本（可能是 UTF-16 文件被直接粘贴），" +
                    "请改用文件导入或另存为 UTF-8",
            )
        }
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
        val bytes = try {
            GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
                // 限长读：压缩包能膨胀出任意大文本，不能先全读进内存再判大小
                val buffer = ByteArray(64 * 1024)
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > SandboxLimits.MAX_IMPORTED_BYTES) {
                        throw CustomSourceException(
                            "脚本解压后太大（上限 ${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB）",
                        )
                    }
                }
                out.toByteArray()
            }
        } catch (e: CustomSourceException) {
            throw e
        } catch (e: Exception) {
            throw CustomSourceException("gz_ 压缩脚本解不开：${e.message ?: "格式不对"}")
        }
        // 压缩包里同样可能是 GBK/UTF-16 存的脚本，走与文件导入同一套
        // 编码识别；以前宽容 UTF-8 解码把中文注释全替换成 �
        return decodeImportedBytes(bytes)
            .trim { it.isWhitespace() || it == '\uFEFF' }
    }

    /** 读头注释元信息；没有 @name 时用调用方给的兜底名（文件名/链接尾巴） */
    fun parseMeta(script: String, fallbackName: String): ScriptMeta {
        // 只看文件头附近的块注释，避免把正文里 @version 之类的字符串
        // 当元信息。头部可能先有一段许可证注释再跟 @name 头；许可证
        // 里偶然提到一句 @name 也不能抢走真正的头——按认识的字段数
        // 打分，字段最全的那段才是头注释（同分取靠前的）。
        val head = script.take(8192)
        val comments = Regex("""/\*[\s\S]*?\*/""").findAll(head).map { it.value }.toList()
        val comment = comments.maxByOrNull { candidate ->
            FIELD.findAll(candidate)
                .map { it.groupValues[1].lowercase() }
                .filter { it in KNOWN_FIELDS }
                .distinct().count()
        }.orEmpty()
        // 同一字段写两次取第一次：头注释的正文里再提一句 @name
        // 不该把脚本名改掉
        val fields = LinkedHashMap<String, String>()
        for (match in FIELD.findAll(comment)) {
            val key = match.groupValues[1].lowercase()
            if (key !in fields) {
                val value = match.groupValues[2].trim().trimEnd('*').trim()
                fields[key] = value.take(FIELD_CAPS[key] ?: 500)
            }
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
