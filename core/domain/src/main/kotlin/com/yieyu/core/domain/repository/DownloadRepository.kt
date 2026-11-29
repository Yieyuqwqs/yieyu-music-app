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
interface DownloadRepository {

    val tasks: StateFlow<List<DownloadTask>>

    /** 目标目录展示名（null = 还没选） */
    val targetDirLabel: StateFlow<String?>

    val hasTargetDir: Boolean

    /** 用户选好 SAF 目录后调用；传 null 表示清除 */
    fun setTargetDir(treeUri: String?, label: String?)

    /** 批量入队；返回实际新增的数量（已在队列/已完成的不重复加） */
    fun enqueue(songs: List<Song>, quality: AudioQuality = AudioQuality.HIGH): Int

    fun pause(id: String)

    fun resume(id: String)

    fun retry(id: String)

    /** 从列表移除；未完成的会先取消，已下载的文件**不删**（用户没说要删文件） */
    fun remove(id: String)

    fun clearFinished()

    /**
     * 往用户选定的下载目录里追加一行诊断日志（文件名 `playback-log.txt`）。
     *
     * 为什么放在这个端口上：设备上没有 adb、没有 Shizuku、拿不到 logcat，
     * 而 SAF 目录是**唯一**一个我们既有写权限、用户又能查看、我还能读到的地方。
     * 没有选目录时返回 false，调用方自行忽略。
     */
    fun writeDiagnostic(entry: String): Boolean
}
