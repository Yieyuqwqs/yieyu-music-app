package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.model.Song
import kotlinx.coroutines.flow.StateFlow

/**
 * 离线下载。
 *
 * 几条对 UI 的承诺：
 * 1. [tasks] 是唯一事实来源，新的在前；进度变化直接反映在里面，不需要轮询；
 * 2. 所有方法同步返回、立即生效，真正的网络与写盘在后台队列里；
 * 3. **不抛异常**——下载失败写进任务的 `error` 字段，由 UI 展示；
 * 4. 进程被杀后重启：当时 RUNNING 的任务会被改成 PAUSED，用户点「继续」即可，
 *    已下载的部分靠断点续传保留（不支持续传的服务端会从头下，进度会回退，这是如实的）。
 */
/** 下载文件占用（设置页缓存统计用）：字节数以 SAF 目录里真实文件大小为准 */
data class DownloadFilesUsage(
    val bytes: Long = 0L,
    /** 目录里对得上任务的文件数 */
    val fileCount: Int = 0,
    /** 排队/下载中/暂停的任务数（清理时受保护，不删） */
    val activeCount: Int = 0,
    /** 已完成任务数（可清理的对象） */
    val finishedCount: Int = 0,
)

/**
 * 一个下载任务对应的真实文件状态（下载页文件管理用）。
 * [sizeBytes] 为 null = 查不到（没选目录/授权失效），与「文件不存在」
 * （[exists]=false）严格区分，不把未知显示成 0 或已删除。
 */
data class DownloadedFileInfo(
    val taskId: String,
    val fileName: String?,
    val exists: Boolean,
    val sizeBytes: Long?,
    /** 可打开定位的 SAF 文档 Uri（字符串形态，domain 不碰 android.net.Uri） */
    val documentUri: String?,
)

/** 下载文件名模板；唯一性后缀 [平台-id 音质] 恒保留，防同名/不同音质互相覆盖与续传串文件 */
enum class DownloadNameTemplate(val label: String) {
    ARTIST_TITLE("歌手 - 歌名"),
    TITLE_ARTIST("歌名 - 歌手"),
    TITLE_ONLY("仅歌名"),
    ALBUM_ARTIST_TITLE("专辑 - 歌手 - 歌名"),
    ;

    companion object {
        fun fromName(name: String?): DownloadNameTemplate =
            entries.firstOrNull { it.name == name } ?: ARTIST_TITLE
    }
}

/** 下载规则：命名模板 / 并发数（1..3）/ 仅 WiFi·有线。改动只影响之后领取的任务，已命名文件不改名 */
data class DownloadRulesSettings(
    val nameTemplate: DownloadNameTemplate = DownloadNameTemplate.ARTIST_TITLE,
    val maxConcurrent: Int = 1,
    val wifiOnly: Boolean = false,
) {
    fun normalized(): DownloadRulesSettings = copy(maxConcurrent = maxConcurrent.coerceIn(1, 3))
}

interface DownloadRepository {

    val tasks: StateFlow<List<DownloadTask>>

    /** 目标目录展示名（null = 还没选） */
    val targetDirLabel: StateFlow<String?>

    val hasTargetDir: Boolean

    /**
     * 下载音质偏好：与播放音质完全解耦，单独持久化。
     * 播放时切 FLAC 不会让下载也跟着下 FLAC（费流量），反之亦然。
     * 默认 HIGH（320k）。
     *
     * 它同时是「上次选择」的记忆：设置页的默认音质和三点菜单里选的音质
     * 是同一份存储、同一个值，不维护第二份记忆免得两边对不上。
     * 菜单里选了哪档，[downloadQuality] 就变成哪档，下次菜单默认高亮它，
     * 设置页看到的也是它；反过来在设置页改了，菜单高亮跟着变。
     */
    val downloadQuality: StateFlow<AudioQuality>

    fun setDownloadQuality(quality: AudioQuality)

    val downloadRules: StateFlow<DownloadRulesSettings>

    fun setDownloadRules(rules: DownloadRulesSettings)

    /** 用户选好 SAF 目录后调用；传 null 表示清除 */
    fun setTargetDir(treeUri: String?, label: String?)

    /**
     * 批量入队；返回实际新增的数量（已在队列/已完成的不重复加）。
     * [quality] 为 null 时用 [downloadQuality] 偏好（下载全部等批量入口走这条）；
     * 显式传档位只用于「撤销移除时按原任务档位恢复」这类场景，
     * 不更新偏好记忆——撤销不该顺手改掉用户的默认音质。
     */
    fun enqueue(songs: List<Song>, quality: AudioQuality? = null): Int

    /**
     * 用户在三点菜单里亲手选了音质时走这条：菜单选择优先，
     * 本次按所选档位入队，并把选择记进 [downloadQuality]（与设置页默认音质同一份）。
     */
    fun enqueueRememberingQuality(songs: List<Song>, quality: AudioQuality): Int {
        setDownloadQuality(quality)
        return enqueue(songs, quality)
    }

    fun pause(id: String)

    fun resume(id: String)

    fun retry(id: String)

    /** 从列表移除；未完成的会先取消，已下载的文件**不删**（用户没说要删文件） */
    fun remove(id: String)

    fun clearFinished()

    /**
     * 下载文件真实占用。查 SAF 目录一次（同步 IO，调用方放 IO 线程）；
     * 目录没选/查不到时退回任务记录的已下载字节，不编造数字。
     */
    fun downloadFilesUsage(): DownloadFilesUsage

    /**
     * 删除**已完成**的下载文件并移除对应任务，返回删除的任务数。
     * 排队/下载中/暂停/失败的任务及其文件一律不动——正在写的和等续传的
     * 不能被「清理」误删。同步 IO，调用方放 IO 线程。
     */
    fun deleteFinishedFiles(): Int

    /**
     * 每个任务的真实文件状态（一次查 SAF 目录）。同步 IO，调用方放 IO 线程。
     * 没选目录时全部 sizeBytes=null（未知），不编造。
     */
    fun downloadedFiles(): List<DownloadedFileInfo>

    /**
     * 删除指定任务的文件并移除任务，返回实际删除数。
     * 只删已完成/失败的：排队/下载中/暂停的受保护（正在写/等续传），
     * 混在 [ids] 里也会被跳过。文件本就不存在时只移除任务。
     * 同步 IO，调用方放 IO 线程。
     */
    fun deleteDownloadFiles(ids: Collection<String>): Int


    companion object {
        /** 还没选下载目录：下载页占位文案与下载引擎失败原因共用，避免两处各改一半 */
        const val MSG_NO_DOWNLOAD_DIR = "还没有选择下载目录"

        /** 下载目录写不进去：下载引擎失败原因共用同一句人话 */
        const val MSG_CANNOT_WRITE_DOWNLOAD_DIR = "无法写入下载目录"
    }
}
