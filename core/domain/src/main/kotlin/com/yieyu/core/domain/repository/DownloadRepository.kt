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

interface DownloadRepository {

    val tasks: StateFlow<List<DownloadTask>>

    /** 目标目录展示名（null = 还没选） */
    val targetDirLabel: StateFlow<String?>

    val hasTargetDir: Boolean

    /**
     * 下载音质偏好：与播放音质完全解耦，单独持久化。
     * 播放时切 FLAC 不会让下载也跟着下 FLAC（费流量），反之亦然。
     * 默认 HIGH（320k）。
     */
    val downloadQuality: StateFlow<AudioQuality>

    fun setDownloadQuality(quality: AudioQuality)

    /** 用户选好 SAF 目录后调用；传 null 表示清除 */
    fun setTargetDir(treeUri: String?, label: String?)

    /**
     * 批量入队；返回实际新增的数量（已在队列/已完成的不重复加）。
     * [quality] 为 null 时用 [downloadQuality] 偏好（绝大多数入口走这条）；
     * 显式传档位只用于「撤销移除时按原任务档位恢复」这类场景。
     */
    fun enqueue(songs: List<Song>, quality: AudioQuality? = null): Int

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
     * 往用户选定的下载目录里追加一行诊断日志（文件名 `playback-log.txt`）。
     *
     * 为什么放在这个端口上：设备上没有 adb、没有 Shizuku、拿不到 logcat，
     * 而 SAF 目录是**唯一**一个我们既有写权限、用户又能查看、我还能读到的地方。
     * 没有选目录时返回 false，调用方自行忽略。
     */
    fun writeDiagnostic(entry: String): Boolean

    companion object {
        /** 还没选下载目录：下载页占位文案与下载引擎失败原因共用，避免两处各改一半 */
        const val MSG_NO_DOWNLOAD_DIR = "还没有选择下载目录"

        /** 下载目录写不进去：下载引擎与真机报告落盘共用同一句人话 */
        const val MSG_CANNOT_WRITE_DOWNLOAD_DIR = "无法写入下载目录"
    }
}
