package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform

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

/**
 * 下载音质的一个可选项。[note] 是如实标注：没实测过的档位、文件很大的档位
 * 都写在明处，不让用户以为选了就一定下到那一档。
 */
data class DownloadQualityOption(
    val quality: AudioQuality,
    val note: String? = null,
)

/**
 * 各平台下载能选的音质档位，以直连/解析实际支持为准（2026-12-11 实测口径）。
 * 下载与播放同一条链：先平台直连、再解析网关（见 DownloadManager）。
 *
 * - 网易云：128k/320k/flac/flac24bit/master 五档全部实测 200，给全档；
 * - 酷我：网关五档词都能发，320k 以上未逐档实测，如实标注；
 * - QQ：登录后直连 vkey 有 128k/320k/FLAC 三档（付费曲目仍拿不到）；
 * - 酷狗/汽水：直连只有约 128k–256k 两档，给 STANDARD/HIGH，
 *   不给点了也下不到的无损假档位；
 * - 哔哩：AAC 两档之外，Hi-Res 视频在大会员登录时下发 FLAC(30251)，
 *   给 FLAC 档并注明条件，拿不到自动降档（匿名实测节点存在但流为空）；
 * - JOOX：直连最高 320k（r320Url），给 STANDARD/HIGH；地区受限时
 *   如实失败。番茄：未接入，返回空列表，UI 据此明说无法下载。
 */
fun MusicPlatform.downloadQualityOptions(): List<DownloadQualityOption> = when (this) {
    MusicPlatform.FANQIE -> emptyList()
    MusicPlatform.JOOX, MusicPlatform.KUGOU, MusicPlatform.QISHUI -> listOf(
        DownloadQualityOption(AudioQuality.STANDARD),
        DownloadQualityOption(AudioQuality.HIGH, "直连最高档，实际码率以平台为准"),
    )
    MusicPlatform.BILIBILI -> listOf(
        DownloadQualityOption(AudioQuality.STANDARD),
        DownloadQualityOption(AudioQuality.HIGH, "约 192k AAC，实际码率以视频为准"),
        DownloadQualityOption(
            AudioQuality.FLAC,
            "Hi-Res 无损（需大会员登录且视频有 Hi-Res 源，否则自动降档）",
        ),
    )
    MusicPlatform.QQ -> listOf(
        DownloadQualityOption(AudioQuality.STANDARD),
        DownloadQualityOption(AudioQuality.HIGH),
        DownloadQualityOption(AudioQuality.FLAC, "无损（需登录且曲目有无损源）"),
    )
    MusicPlatform.NETEASE, MusicPlatform.KUWO -> AudioQuality.entries.map { quality ->
        DownloadQualityOption(
            quality = quality,
            note = when {
                this != MusicPlatform.NETEASE &&
                    quality.ordinal > AudioQuality.HIGH.ordinal ->
                    "未逐档实测，解析不到自动降档"
                quality == AudioQuality.FLAC -> "无损"
                quality == AudioQuality.FLAC_24BIT -> "Hi-Res"
                quality == AudioQuality.MASTER -> "母带级，文件很大"
                else -> null
            },
        )
    }
}

/**
 * 选音质时要先说清的平台级情况（与 [downloadQualityOptions] 配套展示）。
 * null 表示没什么特别要交代的。
 */
fun MusicPlatform.downloadQualityNote(): String? = when (this) {
    MusicPlatform.FANQIE -> "${label}未接入，无法下载"
    MusicPlatform.JOOX -> "JOOX 需服务区网络+账号直连下载；大陆地区受限（code=-2）时会如实失败"
    MusicPlatform.QQ -> "QQ 需登录后直连下载；未登录时解析网关回 403"
    MusicPlatform.KUGOU -> "酷狗免费曲目可直连下载；付费曲目需 VIP 登录"
    MusicPlatform.QISHUI ->
        "汽水版权曲目匿名只有试听、网关直链是加密的，下不到完整版时会如实失败"
    MusicPlatform.BILIBILI ->
        "下载的是视频的音频流（多P视频下当前选定的一P，默认 P1）"
    else -> null
}
