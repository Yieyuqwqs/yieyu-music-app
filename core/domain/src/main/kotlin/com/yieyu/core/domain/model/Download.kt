package com.yieyu.core.domain.model

/**
 * 下载任务的状态机。
 *
 * 只有这几个转换是合法的：
 * QUEUED → RUNNING / PAUSED（用户暂停）
 * RUNNING → DONE / FAILED / PAUSED（用户暂停或进程被杀）
 * FAILED / PAUSED → QUEUED（重试 / 继续）
 * DONE 是终态，不能再转（要重下先删掉任务）
 */
enum class DownloadState {
    QUEUED,
    RUNNING,
    PAUSED,
    DONE,
    FAILED,
}

/**
 * 一个下载任务。
 *
 * [id] 由「歌曲 id + 音质」组成：同一首歌下载 320k 和 FLAC 是两个文件，
 * 用歌曲 id 单独当主键会互相覆盖。
 */
data class DownloadTask(
    val id: String,
    val song: Song,
    val quality: AudioQuality,
    val state: DownloadState = DownloadState.QUEUED,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null,
    val createdAt: Long = 0L,
    /** 保存后的文件名；DONE 之后用来在目标目录里找回它 */
    val fileName: String? = null,
    /** 解析服务实际给的音质（可能低于请求的 [quality]）；还没解析过为 null */
    val actualQuality: AudioQuality? = null,
) {
    /** 0f～1f；总长度未知（服务器没给 Content-Length）时返回 0 */
    val progress: Float
        get() = if (totalBytes <= 0L) 0f else (bytesDownloaded.toFloat() / totalBytes).coerceIn(0f, 1f)

    /** 还在队列里、正在跑、或暂停着等继续 */
    val isActive: Boolean
        get() = state == DownloadState.QUEUED ||
            state == DownloadState.RUNNING ||
            state == DownloadState.PAUSED
}
