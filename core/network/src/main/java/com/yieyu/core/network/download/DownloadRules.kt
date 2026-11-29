package com.yieyu.core.network.download

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.DownloadTask

/**
 * 下载里所有"能脱离 Android 讲清楚"的规则。
 *
 * 单独抽出来的原因和 LibraryCodec 一样：文件名清洗、扩展名识别、状态归一
 * 是最容易出错又最容易测的部分，不该埋在服务里靠真机撞。
 */
internal object DownloadRules {

    /** 文件名上限：太长的名字在部分文件系统上会被截断甚至创建失败 */
    const val MAX_NAME_LENGTH = 80

    /** 这些字符在 FAT/exFAT/部分 SAF 提供方上非法或会被转义 */
    private val ILLEGAL = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    private val KNOWN_EXTENSIONS = setOf("mp3", "flac", "m4a", "aac", "ogg", "wav", "ape")

    /** 任务 id：同一首歌不同音质是两个文件，所以音质必须进主键 */
    fun taskId(songId: String, quality: AudioQuality): String = "$songId@${quality.apiValue}"

    fun sanitize(raw: String): String {
        val cleaned = buildString(raw.length) {
            raw.forEach { ch ->
                append(
                    when {
                        ch in ILLEGAL -> ' '
                        ch.isISOControl() -> ' '
                        else -> ch
                    },
                )
            }
        }
        // 连续空白压成一个空格；首尾空白去掉；结尾的点在 Windows/SMB 上会出问题
        return cleaned.replace(Regex("\\s+"), " ").trim().trimEnd('.').take(MAX_NAME_LENGTH)
            .ifBlank { "未命名" }
    }

    /** 从直链猜扩展名；猜不到按 mp3（解析服务绝大多数回的是 mp3） */
    fun extensionOf(url: String?): String {
        val path = url
            ?.substringBefore('?')
            ?.substringBefore('#')
            ?: return "mp3"
        val ext = path.substringAfterLast('.', "").lowercase()
        return if (ext in KNOWN_EXTENSIONS) ext else "mp3"
    }

    fun fileName(title: String, artist: String, url: String?): String {
        val base = if (artist.isBlank()) title else "$artist - $title"
        return "${sanitize(base)}.${extensionOf(url)}"
    }

    fun mimeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a", "aac" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        else -> "application/octet-stream"
    }

    fun progressOf(bytes: Long, total: Long): Float =
        if (total <= 0L) 0f else (bytes.toFloat() / total).coerceIn(0f, 1f)

    /** 已经存在同 id 的任务（无论什么状态）就不重复入队 */
    fun shouldEnqueue(existing: List<DownloadTask>, songId: String, quality: AudioQuality): Boolean {
        val id = taskId(songId, quality)
        return existing.none { it.id == id }
    }

    /**
     * 进程重启后的归一：当时还在 RUNNING 的任务其实已经没人在跑了，
     * 显示成"下载中"会永远卡在 37%，只能把它降级成 PAUSED 让用户点继续。
     */
    fun normalizeAfterRestart(tasks: List<DownloadTask>): List<DownloadTask> = tasks.map {
        if (it.state == DownloadState.RUNNING) it.copy(state = DownloadState.PAUSED) else it
    }
}
