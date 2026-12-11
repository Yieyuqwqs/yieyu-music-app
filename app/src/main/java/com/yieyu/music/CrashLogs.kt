package com.yieyu.music

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.yieyu.core.domain.util.LogRedactor
import java.io.File

/** 一份崩溃日志（内部/外部目录同名同大小视为同一份，只列一次） */
data class CrashLogFile(
    val file: File,
    val sizeBytes: Long,
    val modifiedMs: Long,
)

/**
 * 崩溃日志的查看/分享/清理（设置 → 关于 → 崩溃日志）。
 *
 * 分享的是**重新脱敏后**写到 cache/crash-share 的副本：旧版本落盘的
 * 日志没过脱敏，分享前再过一遍 [LogRedactor]，不把原文件直接递出去。
 * FileProvider 只暴露 cache/crash-share（见 res/xml/file_paths.xml）。
 */
object CrashLogs {

    /** 同步文件遍历，调用方放 IO 线程 */
    fun list(context: Context): List<CrashLogFile> {
        val dirs = listOfNotNull(
            File(context.filesDir, "crash"),
            context.getExternalFilesDir(null)?.let { File(it, "crash") },
        )
        val seen = HashSet<String>()
        val result = mutableListOf<CrashLogFile>()
        for (dir in dirs) {
            val files = runCatching {
                dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            }.getOrNull() ?: continue
            for (file in files) {
                // 内部 last.txt 与 crash-<stamp>.txt 内容相同，只留带时间戳的那份
                if (file.name == "last.txt") continue
                val key = "${file.length()}:${file.lastModified() / 1000}"
                if (!seen.add(key)) continue
                result += CrashLogFile(file, file.length(), file.lastModified())
            }
        }
        return result.sortedByDescending { it.modifiedMs }
    }

    fun totalBytes(context: Context): Long = list(context).sumOf { it.sizeBytes }

    /** 读一份日志并脱敏（旧日志没脱过敏）；超长截断，查看页不卡 */
    fun readRedacted(file: File, maxChars: Int = 60_000): String {
        val text = runCatching {
            file.inputStream().bufferedReader().use { reader ->
                val buf = CharArray(maxChars)
                var total = 0
                while (total < maxChars) {
                    val read = reader.read(buf, total, maxChars - total)
                    if (read <= 0) break
                    total += read
                }
                if (total <= 0) "" else String(buf, 0, total)
            }
        }.getOrDefault("")
        val redacted = LogRedactor.redact(text)
        return if (file.length() > maxChars) {
            redacted + "\n…（已截断，完整日志在文件里）"
        } else {
            redacted
        }
    }

    /**
     * 一键分享：脱敏副本 + 系统分享面板。返回 false = 没日志或写副本失败，
     * 调用方如实提示，不假装分享出去了。
     */
    fun share(context: Context, log: CrashLogFile): Boolean {
        val shareDir = File(context.cacheDir, "crash-share").apply { mkdirs() }
        val copy = File(shareDir, "yieyu-crash-${log.modifiedMs}.txt")
        val written = runCatching {
            copy.writeText(LogRedactor.redact(log.file.readText()))
        }.isSuccess
        if (!written) return false
        val uri = runCatching {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                copy,
            )
        }.getOrNull() ?: return false
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "YieYu Music 崩溃日志（已脱敏）")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            // 调用方可能在 IO 线程（写副本），NEW_TASK 让启动不依赖线程
            context.startActivity(
                Intent.createChooser(intent, "分享崩溃日志")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrDefault(false)
    }

    /** 清空全部崩溃日志（内部+外部），返回删掉的文件数 */
    fun clearAll(context: Context): Int {
        var deleted = 0
        val dirs = listOfNotNull(
            File(context.filesDir, "crash"),
            context.getExternalFilesDir(null)?.let { File(it, "crash") },
        )
        for (dir in dirs) {
            runCatching {
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && file.delete()) deleted++
                }
            }
        }
        runCatching { File(context.cacheDir, "crash-share").deleteRecursively() }
        return deleted
    }
}
