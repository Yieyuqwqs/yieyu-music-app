package com.yieyu.core.domain.repository

/** 导入策略 */
enum class BackupImportStrategy {
    /**
     * 合并：收藏/歌单/最近与现有数据取并集（同 id 歌单合并曲目）；
     * 设置与主题保留本机现值，不被备份覆盖。
     */
    MERGE,

    /**
     * 覆盖：收藏/歌单/最近整体替换为备份内容；
     * 设置、主题、均衡预设、搜索历史、当前平台也一并恢复为备份值。
     */
    OVERWRITE,
}

/** 导入前预览：先看清备份里有什么，再决定合并还是覆盖 */
data class BackupPreview(
    val formatVersion: Int,
    val exportedAtMs: Long,
    val favoriteCount: Int,
    val playlistCount: Int,
    val playlistSongCount: Int,
    val recentCount: Int,
    val eqPresetCount: Int,
    val searchHistoryCount: Int,
    val hasTheme: Boolean,
    val hasPlaybackSettings: Boolean,
)

/** 备份文件不合法/损坏，[message] 是可直接给用户看的人话 */
class BackupException(message: String) : Exception(message)

/**
 * 备份与恢复：收藏/歌单/最近/设置/主题导出为单个文件，导入时预览 + 选策略。
 *
 * **导出白名单**（逐项，之外的一律不进文件）：
 * - 收藏、最近播放、歌单的歌曲快照（id/歌名/歌手/专辑/封面/时长/来源平台）；
 * - 播放设置（自动跳过、音频焦点、启动自动播、倍速、变调、淡入淡出、
 *   无缝、响度均衡开关与目标）；
 * - 音效设置（EQ 开关/预设/曲线、混响、环绕、Vinyl、Hi-Res、主增益、HRTF 意图）；
 * - 当前搜索平台、搜索历史关键词；
 * - 主题参数（模糊/遮罩/玻璃/强调色/深浅文字/歌词动效与字体参数）；
 * - 用户自存均衡预设（名称 + 31 段增益）；
 * - 首页问候开关与昵称（旧备份无此字段，导入时保留本机现值）。
 *
 * **明确排除**：解析服务地址与 API 密钥（RemoteApiSettings 全部）、
 * 任何 cookie/登录态（本 App 本来也不存）、主题背景图文件与其本机路径、
 * 下载任务与下载目录授权、播放队列与进度、听歌统计。
 */
interface BackupRepository {

    /** 生成备份文件全文（JSON，带格式版本与 SHA-256 校验和） */
    fun exportText(nowMs: Long = System.currentTimeMillis()): String

    /**
     * 解析并校验备份全文，返回预览。校验失败抛 [BackupException]。
     * 解析结果在内部暂存，[applyImport] 应用的正是这份（避免预览与应用不是同一份）。
     */
    fun previewImport(text: String): BackupPreview

    /** 应用最近一次 [previewImport] 的备份；没有待导入内容时抛 [BackupException] */
    fun applyImport(strategy: BackupImportStrategy)

    /** 放弃待导入内容（用户在预览里点了取消） */
    fun discardImport()

    companion object {
        /** 备份文件大小上限：正常几千首歌也就几百 KB，超过说明不是我们的文件；读文件与解码两道关共用 */
        const val MAX_BACKUP_BYTES = 20 * 1024 * 1024

        /** 超过 [MAX_BACKUP_BYTES] 时给用户看的人话，UI 限长读与解码校验共用 */
        const val MSG_FILE_TOO_LARGE = "文件太大了，不像本 App 的备份文件"
    }
}
