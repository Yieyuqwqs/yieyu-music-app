package com.yieyu.core.domain.repository

/** 导入策略 */
enum class BackupImportStrategy {
    /** 合并：收藏/歌单/最近与现有数据取并集（同 id 歌单合并曲目）；设置与主题保留本机现值，不被备份覆盖。 */
    MERGE,

    /** 覆盖：收藏/歌单/最近整体替换为备份内容；设置、主题、均衡预设、搜索历史、当前平台也一并恢复为备份值。 */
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
    /** 含 app 层杂项设置（语言/界面/桌面歌词等）；旧备份为 false */
    val hasExtraSettings: Boolean = false,
    /** 备份里记录的已下载字体数（文件不随备份走，恢复后需重新下载） */
    val downloadedFontCount: Int = 0,
    /** 备份时用了视频壁纸（视频文件不随备份走，恢复保留本机壁纸） */
    val hasVideoWallpaper: Boolean = false,
    /** 桌面歌词版式枚举名（双行/单行/极简无底/卡片）；旧备份无此项为 null */
    val desktopLyricStyle: String? = null,
    /** 番茄专注记录条数（设置与记录随备份走）；旧备份为 0 */
    val focusRecordCount: Int = 0,
    /** 含流量历史聚合（按天×平台×类别字节）；旧备份为 false */
    val hasDataUsageHistory: Boolean = false,
    /** 含敲击切歌/空间声场等传感器与声场设置；旧备份为 false */
    val hasSensorSettings: Boolean = false,
    /** 房间声学档案数（当前应用曲线在音效设置里）；旧备份为 0 */
    val roomProfileCount: Int = 0,
    /** 内嵌随备份走的导入 IR 文件数；旧备份为 0 */
    val importedIrCount: Int = 0,
    /** 导出时因超上限未随备份的导入 IR 数（明示，不静默丢） */
    val importedIrSkippedCount: Int = 0,
    /** 含高级批音效（头追踪/个人HRTF/扩展器/房间EQ/IR来源）；旧备份为 false，导入保留本机这组 */
    val hasAdvancedAudioSettings: Boolean = false,
    /** 含智能缓存/音乐闹钟/歌词校准/录音格式等设置；旧备份为 false */
    val hasSmartAlarmSettings: Boolean = false,
) {
    /** 桌面歌词版式的人话名；不认识的枚举名如实显示原名，不猜 */
    val desktopLyricStyleLabel: String?
        get() = when (desktopLyricStyle) {
            null -> null
            "DOUBLE" -> "双行"
            "SINGLE" -> "单行"
            "MINIMAL" -> "极简无底"
            "CARD" -> "卡片"
            else -> desktopLyricStyle
        }
}

/** 备份文件不合法/损坏，[message] 是可直接给用户看的人话 */
class BackupException(message: String) : Exception(message)

/** 备份与恢复：收藏/歌单/最近/设置/主题导出为单个文件，导入时预览 + 选策略。 */
interface BackupRepository {

    /** 生成备份文件全文（JSON，带格式版本与 SHA-256 校验和） */
    fun exportText(nowMs: Long = System.currentTimeMillis()): String

    /** 解析并校验备份全文，返回预览。校验失败抛 [BackupException]。解析结果在内部暂存，
     * [applyImport] 应用的正是这份（避免预览与应用不是同一份）。 */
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
