package com.yieyu.core.player

import android.content.Context
import com.yieyu.core.domain.util.IrLibrary
import java.io.File
import java.util.UUID

/** 用户导入 IR 的存储（音乐厅卷积 IR 库的导入侧）。 */
object IrLibraryStore {

    const val MAX_IMPORTED = 32

    private const val PREFS = "ir_library"
    private const val KEY_ENTRIES = "entries"
    private const val DIR_NAME = "ir_library"

    /** 一个已导入的 IR（索引条目；文件内容按 [id] 读） */
    data class ImportedIr(
        val id: String,
        val name: String,
        val channels: Int,
        val sampleRate: Int,
        val durationSeconds: Float,
        val sizeBytes: Long,
        val createdAtMs: Long,
    )

    sealed interface ImportOutcome {
        data class Success(val entry: ImportedIr) : ImportOutcome

        /** WAV 校验失败（原因见 IrLibrary.ImportError，界面逐项引导） */
        data class Invalid(val error: IrLibrary.ImportError) : ImportOutcome

        /** 已达导入上限，先删旧的 */
        data object LibraryFull : ImportOutcome

        /** 写文件失败（存储不可用等） */
        data object IoFailure : ImportOutcome
    }

    private val lock = Any()

    fun list(context: Context): List<ImportedIr> = synchronized(lock) {
        readEntries(context)
    }

    fun entry(context: Context, id: String?): ImportedIr? =
        id?.takeUnless { it.isBlank() }
            ?.let { wanted -> list(context).firstOrNull { it.id == wanted } }

    /** 导入一个 IR 文件：校验+归一化（IrLibrary）→ 写文件 → 记索引。任一步失败都不留半成品（文件写失败删残文件，
     * 索引不记）。调用方在后台线程调用（解码+写盘）。 */
    fun import(
        context: Context,
        displayName: String,
        bytes: ByteArray,
    ): ImportOutcome {
        val normalized = when (val result = IrLibrary.parseAndNormalize(bytes)) {
            is IrLibrary.ImportResult.Success -> result
            is IrLibrary.ImportResult.Failure ->
                return ImportOutcome.Invalid(result.error)
        }
        synchronized(lock) {
            val entries = readEntries(context)
            entries.takeIf { it.size >= MAX_IMPORTED }
                ?.let { return ImportOutcome.LibraryFull }
            val id = "ir_" + UUID.randomUUID().toString().replace("-", "")
                .take(16)
            val file = irFile(context, id)
            val written = runCatching {
                file.parentFile?.mkdirs()
                file.writeBytes(normalized.wavBytes)
            }.isSuccess
            written.takeUnless { it }?.let {
                runCatching { file.delete() }
                return ImportOutcome.IoFailure
            }
            val entry = ImportedIr(
                id = id,
                name = sanitizeName(displayName),
                channels = normalized.info.channels,
                sampleRate = normalized.info.sampleRate,
                durationSeconds = normalized.info.durationSeconds,
                sizeBytes = normalized.wavBytes.size.toLong(),
                createdAtMs = System.currentTimeMillis(),
            )
            writeEntries(context, entries + entry)
            return ImportOutcome.Success(entry)
        }
    }

    /** 备份恢复一个导入 IR：按备份里的原 id 写回（音效设置 irImportedId 引用不断），
     * 同 id 已存在则整份替换。 */
    fun restore(
        context: Context,
        id: String,
        displayName: String,
        bytes: ByteArray,
    ): Boolean {
        id.takeIf { isSafeId(it) } ?: return false
        val normalized = when (val result = IrLibrary.parseAndNormalize(bytes)) {
            is IrLibrary.ImportResult.Success -> result
            is IrLibrary.ImportResult.Failure -> return false
        }
        synchronized(lock) {
            val entries = readEntries(context)
            entries.takeIf { list ->
                list.none { it.id == id } && list.size >= MAX_IMPORTED
            }?.let { return false }
            val file = irFile(context, id)
            val written = runCatching {
                file.parentFile?.mkdirs()
                file.writeBytes(normalized.wavBytes)
            }.isSuccess
            written.takeIf { it } ?: return false
            val entry = ImportedIr(
                id = id,
                name = sanitizeName(displayName),
                channels = normalized.info.channels,
                sampleRate = normalized.info.sampleRate,
                durationSeconds = normalized.info.durationSeconds,
                sizeBytes = normalized.wavBytes.size.toLong(),
                createdAtMs = entries.firstOrNull { it.id == id }
                    ?.createdAtMs ?: System.currentTimeMillis(),
            )
            writeEntries(
                context,
                entries.filterNot { it.id == id } + entry,
            )
            return true
        }
    }

    /** 读导入 IR 的 WAV 字节；不存在/读失败返回 null（调用方如实回退） */
    fun read(context: Context, id: String?): ByteArray? =
        id?.takeUnless { it.isBlank() || !isSafeId(it) }
            ?.let { irFile(context, it) }
            ?.takeIf { it.isFile }
            ?.let { file -> runCatching { file.readBytes() }.getOrNull() }

    /** 删除一个导入 IR（文件 + 索引）。正在播放使用中的删除由调用方先切回内置/合成再删（界面层负责顺序），这里只管存储一致性：
     * 先摘索引再删文件，删文件失败也只剩孤儿文件、不再出现在列表。 */
    fun delete(context: Context, id: String): Boolean = synchronized(lock) {
        val entries = readEntries(context)
            .takeIf { list -> list.any { it.id == id } } ?: return false
        writeEntries(context, entries.filterNot { it.id == id })
        id.takeIf { isSafeId(it) }
            ?.let { runCatching { irFile(context, it).delete() } }
        true
    }

    private fun irFile(context: Context, id: String): File =
        File(File(context.filesDir, DIR_NAME), "$id.wav")

    /** id 只允许自生成字符集，防路径穿越（索引被写脏时也不越界删文件） */
    private fun isSafeId(id: String): Boolean =
        id.length in 4..64 && id.all { it.isLetterOrDigit() || it == '_' }

    private fun sanitizeName(name: String): String {
        val cleaned = name.replace('\t', ' ').replace('\n', ' ')
            .replace('\r', ' ').trim()
        return cleaned.ifBlank { "导入的 IR" }.take(64)
    }

    private fun readEntries(context: Context): List<ImportedIr> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, null) ?: return emptyList()
        return raw.lineSequence()
            .map { it.split('\t') }
            .filter { it.size >= 7 && isSafeId(it[0]) }
            .mapNotNull { parts ->
            val id = parts[0]
            ImportedIr(
                id = id,
                name = parts[1].ifBlank { "导入的 IR" },
                channels = parts[2].toIntOrNull() ?: return@mapNotNull null,
                sampleRate = parts[3].toIntOrNull() ?: return@mapNotNull null,
                durationSeconds = (parts[4].toIntOrNull()
                    ?: return@mapNotNull null) / 1000f,
                sizeBytes = parts[5].toLongOrNull() ?: 0L,
                createdAtMs = parts[6].toLongOrNull() ?: 0L,
            )
        }.toList()
    }

    private fun writeEntries(context: Context, entries: List<ImportedIr>) {
        val raw = entries.joinToString("\n") { entry ->
            listOf(
                entry.id,
                sanitizeName(entry.name),
                entry.channels.toString(),
                entry.sampleRate.toString(),
                (entry.durationSeconds * 1000).toInt().toString(),
                entry.sizeBytes.toString(),
                entry.createdAtMs.toString(),
            ).joinToString("\t")
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ENTRIES, raw).apply()
    }
}
