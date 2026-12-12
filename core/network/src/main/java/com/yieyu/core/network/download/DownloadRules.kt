package com.yieyu.core.network.download

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadNameTemplate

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

    private val KNOWN_EXTENSIONS = setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "ape", "aif", "aiff")

    /** Windows 保留名：叫 CON.mp3 的文件在 SMB/Windows 侧建不出来 */
    private val RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    /** 任务 id：同一首歌不同音质是两个文件，所以音质必须进主键 */
    fun taskId(songId: String, quality: AudioQuality): String = "$songId@${quality.apiValue}"

    /** 任务 id（复合键版）：不同平台同 id 是两首歌，平台也必须进主键 */
    fun taskId(song: Song, quality: AudioQuality): String =
        "${song.source.apiValue}:${song.id}@${quality.apiValue}"

    fun sanitize(raw: String): String {
        val cleaned = buildString(raw.length) {
            raw.forEach { ch ->
                append(
                    when {
                        ch in ILLEGAL -> ' '
                        ch.isISOControl() -> ' '
                        // 零宽/双向控制字符会让文件名看起来和实际不是一回事
                        ch in '\u200B'..'\u200F' || ch in '\u202A'..'\u202E' || ch == '\uFEFF' -> ' '
                        else -> ch
                    },
                )
            }
        }
        // 连续空白压成一个空格；首尾空白/点去掉（结尾的点在 Windows/SMB 上会出问题，
        // 开头的点会变成隐藏文件）；截断后再收一次尾，免得截出尾随空格/点或半个代理对
        var result = cleaned.replace(Regex("\\s+"), " ").trim().trim('.').trim()
            .take(MAX_NAME_LENGTH).trimEnd().trimEnd('.').trimEnd()
        if (result.isNotEmpty() && result.last().isHighSurrogate()) result = result.dropLast(1)
        if (result.uppercase() in RESERVED_NAMES) result += "_"
        return result.ifBlank { "未命名" }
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

    /**
     * 下载落盘文件名：带平台/id/音质后缀。
     * 只用「歌手 - 歌名」时，同名不同歌、同一首歌的不同音质会写进同一个文件，
     * 断点续传还会把 A 歌的后半段接到 B 歌后面，文件直接损坏。
     */
    fun fileName(
        song: Song,
        quality: AudioQuality,
        url: String?,
        template: DownloadNameTemplate = DownloadNameTemplate.ARTIST_TITLE,
    ): String {
        val parts = when (template) {
            DownloadNameTemplate.ARTIST_TITLE -> listOf(song.artist, song.title)
            DownloadNameTemplate.TITLE_ARTIST -> listOf(song.title, song.artist)
            DownloadNameTemplate.TITLE_ONLY -> listOf(song.title)
            DownloadNameTemplate.ALBUM_ARTIST_TITLE ->
                listOf(song.album.orEmpty(), song.artist, song.title)
        }
        val base = parts.map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString(" - ").ifBlank { song.title }
        val suffix = " [${song.source.apiValue}-${sanitize(song.id).take(24)} ${quality.label}]"
        val room = (MAX_NAME_LENGTH - suffix.length).coerceAtLeast(1)
        return "${sanitize(base).take(room).trimEnd()}$suffix.${extensionOf(url)}"
    }

    fun mimeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a", "aac" -> "audio/mp4"
        "ogg", "opus" -> "audio/ogg"
        "wav", "aif", "aiff" -> "audio/wav"
        "ape" -> "audio/x-ape"
        else -> "application/octet-stream"
    }

    fun progressOf(bytes: Long, total: Long): Float =
        if (total <= 0L) 0f else (bytes.toFloat() / total).coerceIn(0f, 1f)

    /** 已经存在同 id 的任务（无论什么状态）就不重复入队 */
    fun shouldEnqueue(existing: List<DownloadTask>, songId: String, quality: AudioQuality): Boolean {
        val id = taskId(songId, quality)
        return existing.none { it.id == id }
    }

    /** 复合键版：同时认新格式 id 和旧格式 id（升级前存下的任务不能重复入队） */
    fun shouldEnqueue(existing: List<DownloadTask>, song: Song, quality: AudioQuality): Boolean {
        if (song.id.isBlank()) return false
        val id = taskId(song, quality)
        val legacyId = taskId(song.id, quality)
        return existing.none { task ->
            task.id == id ||
                (task.id == legacyId && task.song.source == song.source && task.song.id == song.id)
        }
    }

    /**
     * 进程重启后的归一：当时还在 RUNNING 的任务其实已经没人在跑了，
     * 显示成"下载中"会永远卡在 37%，只能把它降级成 PAUSED 让用户点继续。
     */
    fun normalizeAfterRestart(tasks: List<DownloadTask>): List<DownloadTask> = tasks
        .filter { it.id.isNotBlank() && it.song.id.isNotBlank() }
        .distinctBy { it.id }
        .map {
            val normalized = if (it.state == DownloadState.RUNNING) {
                it.copy(state = DownloadState.PAUSED)
            } else {
                it
            }
            normalized.copy(
                bytesDownloaded = normalized.bytesDownloaded.coerceAtLeast(0L),
                totalBytes = normalized.totalBytes.coerceAtLeast(0L),
            )
        }
}
