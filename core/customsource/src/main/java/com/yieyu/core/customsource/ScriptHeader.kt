package com.yieyu.core.customsource

import java.io.ByteArrayInputStream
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

    /** 导入文本 → 明文脚本；超限/解包失败抛 [CustomSourceException]（文案给用户看） */
    fun normalizeImported(raw: String): String {
        val text = raw.trim().trimStart('﻿')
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
        // 只看文件头第一段块注释，避免把正文里 @version 之类的字符串当元信息
        val head = script.take(4096)
        val comment = Regex("""/\*[\s\S]*?\*/""").find(head)?.value.orEmpty()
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
