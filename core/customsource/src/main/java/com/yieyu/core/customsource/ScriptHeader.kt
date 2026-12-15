package com.yieyu.core.customsource

import com.yieyu.core.domain.util.TextScan
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.zip.GZIPInputStream
import kotlin.math.sign

/** 脚本导入前的纯文本处理：解包、限长、读头注释元信息。 */
object ScriptHeader {

    private val KNOWN_FIELDS = setOf("name", "description", "version", "author", "homepage")

    /** 元信息字段落盘/UI 上限：头注释也是不可信输入，8KB 的 @name 不能原样进卡片 */
    /** UTF-32 BOM 头四字节表（与 UTF-16 前两字节相同，必须先认） */
    private val UTF32_BOMS = setOf(
        listOf(0xFF, 0xFE, 0x00, 0x00),
        listOf(0x00, 0x00, 0xFE, 0xFF),
    )

    /** UTF-16 BOM 前两字节 → 字符集表 */
    private val BOM_CHARSETS: Map<Pair<Int?, Int?>, Charset> = mapOf(
        (0xFF to 0xFE) to Charsets.UTF_16LE,
        (0xFE to 0xFF) to Charsets.UTF_16BE,
    )

    private val FIELD_CAPS = mapOf(
        "name" to 120, "description" to 500, "version" to 64,
        "author" to 120, "homepage" to 500,
    )

    /** 导入字节 → 文本（文件/链接两条路共用）：按 BOM 认 UTF-16LE/BE 与 UTF-8，
     * 无 BOM 先严格 UTF-8、失败再 GB18030 兜底。 */
    fun decodeImportedBytes(bytes: ByteArray): String {
        bytes.size.takeIf { it > SandboxLimits.MAX_IMPORTED_BYTES }?.let {
            throw CustomSourceException(
                "脚本文件太大（${bytes.size / 1024}KB，上限 " +
                    "${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB）",
            )
        }
        // UTF-32 的 BOM 前两字节与 UTF-16 相同，不先认出来会被当
        // UTF-16 解出一堆空字节，最后只报一句看不懂的语法错误；
        // 不足 4 字节时 take(4) 长度不够、自然不命中表
        bytes.take(4).map { it.toInt() and 0xFF }
            .takeIf { it in UTF32_BOMS }
            ?.let {
                throw CustomSourceException(
                    "脚本文件是 UTF-32 编码，请另存为 UTF-8 后再导入",
                )
            }
        val bomCharset = BOM_CHARSETS[
            (bytes.getOrNull(0)?.toInt()?.and(0xFF)) to
                (bytes.getOrNull(1)?.toInt()?.and(0xFF)),
        ]
        bomCharset?.let { charset ->
            // 严格解码：截断的 UTF-16（奇数字节/孤代理）以前被宽容
            // 解码替换成 � 后进引擎报语法错误，看不出是文件坏了
            return decodeStrict(bytes, charset) ?: throw encodingError()
        }
        // 合法 JS 源码不含空字节。
        bytes.takeIf { it.any { byte -> byte == 0.toByte() } }?.let {
            return decodeUtf16WithoutBom(bytes) ?: throw encodingError()
        }
        // GB18030 是 GBK/GB2312 的超集，Android ICU 与桌面 JVM 都提供
        return decodeStrict(bytes, Charsets.UTF_8)
            ?: runCatching { Charset.forName("GB18030") }.getOrNull()
                ?.let { decodeStrict(bytes, it) }
                ?.takeIf { '\u0000' !in it }
            ?: throw encodingError()
    }

    private fun encodingError() = CustomSourceException(
        "脚本文件编码解不开（不是 UTF-8 / UTF-16 / GBK 文本），请另存为 UTF-8 后再导入",
    )

    /** 无 BOM 的 UTF-16：空字节落在奇数位是 LE、偶数位是 BE （ASCII 字符的高字节为 0）。两种都试着严格解，
     * 只接受解出不带空字符的那种；都不行返回 null 交给调用方点名编码。 */
    private fun decodeUtf16WithoutBom(bytes: ByteArray): String? {
        val present = bytes.takeIf { it.size % 2 == 0 } ?: return null
        val pairStarts = present.indices step 2
        val leScore = pairStarts.count {
            present[it + 1] == 0.toByte() && present[it] != 0.toByte()
        }
        val beScore = pairStarts.count {
            present[it] == 0.toByte() && present[it + 1] != 0.toByte()
        }
        // 只试空字节格局指向的那一种字节序：两种都试时，纯二进制在错误字节序下也能严格解成无控制字符的怪字被放行（00
        // 9F FF 01 按 BE 是控制字符、按 LE 却「合法」）。符号表选候选：
        // le>be 取 LE、be>le 取 BE、打平两种都试
        val candidates = listOf(
            listOf(Charsets.UTF_16BE),
            listOf(Charsets.UTF_16LE, Charsets.UTF_16BE),
            listOf(Charsets.UTF_16LE),
        )[(leScore - beScore).sign + 1]
        return candidates.firstNotNullOfOrNull { charset ->
            decodeStrict(present, charset)?.takeIf { text ->
                // 纯二进制也能「严格解」成一串无空字符的怪字（如 00 9F FF 01 → U+009F U+FF01）：
                // 真脚本不会带控制字符（制表/回车/换行除外），带了就不是 UTF-16 文本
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
        raw.length.takeIf { it > SandboxLimits.MAX_IMPORTED_CHARS }?.let {
            throw CustomSourceException(
                "脚本太大（约 ${raw.length / 1024}K 字符，上限 " +
                    "${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB）",
            )
        }
        // BOM 可能在空白之后（UTF-16 解码、编辑器拼接都会），连同空白一起剥；
        // shebang 行（#!…）不是 JS，个别 .js 文件带它，剥掉再进引擎
        val trimmed = raw.trim { it.isWhitespace() || it == '\uFEFF' }
        val text = trimmed.takeIf { it.startsWith("#!") }
            ?.substringAfter('\n', "")
            ?.trim { it.isWhitespace() || it == '\uFEFF' }
            ?: trimmed
        text.takeIf { it.isEmpty() }
            ?.let { throw CustomSourceException("脚本内容是空的") }
        val script = text.takeIf { it.startsWith("gz_") }
            ?.let { decodeGz(it.removePrefix("gz_")) } ?: text
        script.takeIf { '\u0000' in it }?.let {
            throw CustomSourceException(
                "脚本里混有空字节，看起来不是纯文本（可能是 UTF-16 文件被直接粘贴），" +
                    "请改用文件导入或另存为 UTF-8",
            )
        }
        val bytes = script.toByteArray(Charsets.UTF_8).size
        bytes.takeIf { it > SandboxLimits.MAX_SCRIPT_BYTES }?.let {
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
                generateSequence { input.read(buffer).takeIf { it >= 0 } }
                    .forEach { read ->
                        out.write(buffer, 0, read)
                        out.size()
                            .takeIf { it > SandboxLimits.MAX_IMPORTED_BYTES }
                            ?.let {
                                throw CustomSourceException(
                                    "脚本解压后太大（上限 " +
                                        "${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB）",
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
        // 只看文件头附近的块注释，避免把正文里 @version 之类的字符串当元信息。
        val head = script.take(8192)
        val comments = blockComments(head)
        val comment = comments.maxByOrNull { candidate ->
            headerFields(candidate)
                .map { it.first.lowercase() }
                .filter { it in KNOWN_FIELDS }
                .distinct().count()
        }.orEmpty()
        // 同一字段写两次取第一次：头注释的正文里再提一句 @name
        // 不该把脚本名改掉
        val fields = headerFields(comment)
            .distinctBy { it.first.lowercase() }
            .associate { match ->
                val key = match.first.lowercase()
                key to match.second.trim().trimEnd('*').trim()
                    .take(FIELD_CAPS[key] ?: 500)
            }
        return ScriptMeta(
            name = fields["name"]?.takeIf { it.isNotBlank() } ?: fallbackName.ifBlank { "未命名音源" },
            description = fields["description"].orEmpty(),
            version = fields["version"].orEmpty(),
            author = fields["author"].orEmpty(),
            homepage = fields["homepage"].orEmpty(),
        )
    }

    /** 块注释逐段：开标记到首个闭标记，不重叠 */
    private fun blockComments(head: String): List<String> =
        TextScan.collect(head) { index ->
            val close = head.indexOf("*/", index + 2)
            (close + 2 to head.substring(index, maxOf(close + 2, index)))
                .takeIf { head.startsWith("/*", index) && close >= 0 }
        }.map { it.second }

    /**
     * 头注释字段 @名 值 逐个：名是 ASCII 词字符段，名后空白段，
     * 值取到行尾或 * 之前。空白段后紧跟 * 或行尾时原口径回退一格
     * 空白作值（trim 后为空），这里同口径。
     */
    private fun headerFields(comment: String): List<Pair<String, String>> =
        TextScan.collect(comment) { index ->
            headerFieldAt(comment, index)
                ?.let { (field, end) -> end to field }
                .takeIf { comment[index] == '@' }
        }.map { it.second }

    /** [at] 处一个字段：返回 ((名, 值), 字段后下标)，形态不成立 null */
    private fun headerFieldAt(
        comment: String,
        at: Int,
    ): Pair<Pair<String, String>, Int>? {
        val nameEnd = TextScan.runEnd(comment, at + 1, TextScan::isWord)
        val spacesEnd = TextScan.skipSpaces(comment, nameEnd)
        var valueStart = spacesEnd
        while (valueStart > nameEnd + 1 &&
            (valueStart >= comment.length || comment[valueStart] in "\r\n*")
        ) {
            valueStart--
        }
        val valueEnd = TextScan.runEnd(comment, valueStart) { it !in "\r\n*" }
        val valid = nameEnd > at + 1 && spacesEnd > nameEnd && valueEnd > valueStart
        val name = comment.substring(at + 1, nameEnd)
        return ((name to comment.substring(valueStart, valueEnd)) to valueEnd)
            .takeIf { valid }
    }
}
