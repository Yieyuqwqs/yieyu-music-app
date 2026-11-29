package com.yieyu.core.network.download

import android.net.Uri
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.model.Song
import com.yieyu.core.network.BuildConfig
import com.yieyu.core.network.source.ResolveClient
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 下载引擎。
 *
 * 设计取舍（都写在明处，不藏着）：
 * - **单线程顺序下载**：同时开几路下载会互相抢带宽，弱网下反而都慢；
 * - **不支持后台被杀后继续**：没有做前台服务，App 进程结束任务就停，
 *   重启后显示 PAUSED，用户点继续会**从断点续传**。这是如实的能力边界；
 * - **断点续传靠 HTTP Range**：服务端回 206 才能续；回 200 就从 0 重写，
 *   并且会如实把进度退回（不装作续上了）；
 * - **失败不重试**：失败就停在 FAILED，把服务端的话原样留给用户点「重试」。
 *   自动重试在解析服务临时故障时会变成"无限重试 + 一直失败"，更难排查。
 */
@Singleton
class DownloadManager @Inject constructor(
    private val client: OkHttpClient,
    private val resolver: ResolveClient,
    private val store: DownloadStore,
    private val storage: SafStorage,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _tasks = MutableStateFlow(DownloadRules.normalizeAfterRestart(store.loadTasks()))
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val _dirLabel = MutableStateFlow(store.loadDirLabel())
    val dirLabel: StateFlow<String?> = _dirLabel.asStateFlow()

    val hasTargetDir: Boolean get() = store.loadTargetUri() != null

    private var worker: Job? = null

    init {
        // 上次没收完的任务：不自动开跑，等用户决定（避免一打开 App 就偷跑流量）
        store.saveTasks(_tasks.value)
    }

    fun setTargetDir(treeUri: String?, label: String?) {
        store.saveTargetDir(treeUri, label)
        _dirLabel.value = label
    }

    fun enqueue(songs: List<Song>, quality: AudioQuality): Int {
        if (songs.isEmpty()) return 0
        // 先在快照上算清楚要加哪些：把计数写在 update 的 lambda 里，CAS 重试会重复累加
        val current = _tasks.value
        val toAdd = songs
            .distinctBy { it.id }
            .filter { DownloadRules.shouldEnqueue(current, it.id, quality) }
        if (toAdd.isEmpty()) return 0
        val now = System.currentTimeMillis()
        _tasks.update { list ->
            list + toAdd.map { song ->
                DownloadTask(
                    id = DownloadRules.taskId(song.id, quality),
                    song = song,
                    quality = quality,
                    state = DownloadState.QUEUED,
                    createdAt = now,
                )
            }
        }
        store.saveTasks(_tasks.value)
        ensureWorker()
        return toAdd.size
    }

    fun pause(id: String) {
        update(id) {
            if (it.state == DownloadState.RUNNING || it.state == DownloadState.QUEUED) {
                it.copy(state = DownloadState.PAUSED)
            } else {
                it
            }
        }
        store.saveTasks(_tasks.value)
    }

    fun resume(id: String) {
        update(id) {
            if (it.state == DownloadState.PAUSED || it.state == DownloadState.FAILED) {
                it.copy(state = DownloadState.QUEUED, error = null)
            } else {
                it
            }
        }
        store.saveTasks(_tasks.value)
        ensureWorker()
    }

    fun retry(id: String) = resume(id)

    fun remove(id: String) {
        _tasks.update { list -> list.filterNot { it.id == id } }
        store.saveTasks(_tasks.value)
    }

    /**
     * 写一行诊断日志到下载目录（`playback-log.txt`）。
     * 没有选目录时静默返回 false —— 诊断失败绝不能影响播放本身。
     */
    fun writeDiagnostic(entry: String): Boolean {
        val treeUri = store.loadTargetUri()?.let { Uri.parse(it) } ?: return false
        val stamp = System.currentTimeMillis()
        return storage.appendText(treeUri, DIAG_FILE, "$stamp $entry\n")
    }

    fun clearFinished() {
        _tasks.update { list -> list.filter { it.state != DownloadState.DONE } }
        store.saveTasks(_tasks.value)
    }

    // ------------------------------------------------------------ 内部

    private fun ensureWorker() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            while (true) {
                val next = _tasks.value.firstOrNull { it.state == DownloadState.QUEUED } ?: break
                runCatching { runTask(next.id) }
                    .onFailure { fail(next.id, it.message ?: "下载失败") }
            }
        }
    }

    private suspend fun runTask(taskId: String) {
        val task = _tasks.value.firstOrNull { it.id == taskId } ?: return
        val treeUri = store.loadTargetUri()?.let { Uri.parse(it) }
            ?: return fail(taskId, "还没有选择下载目录")

        update(taskId) { it.copy(state = DownloadState.RUNNING, error = null) }

        val resolved = runCatching {
            resolver.resolve(task.song.source, task.song.id, task.quality)
        }.getOrElse { return fail(taskId, it.message ?: "获取下载地址失败") }

        val fileName = DownloadRules.fileName(task.song.title, task.song.artist, resolved.url)
        val existing = storage.existingSize(treeUri, fileName) ?: 0L

        val builder = Request.Builder()
            .url(resolved.url)
            .get()
            .header("User-Agent", BuildConfig.STREAM_USER_AGENT)
        if (existing > 0L) builder.header("Range", "bytes=$existing-")

        val response = runCatching { client.newCall(builder.build()).execute() }
            .getOrElse { return fail(taskId, "网络错误：${it.message ?: "未知"}") }

        response.use { res ->
            if (!res.isSuccessful) return fail(taskId, "下载失败：HTTP ${res.code}")
            val append = res.code == 206 && existing > 0L
            val startOffset = if (append) existing else 0L

            val mime = DownloadRules.mimeFor(fileName)
            var opened = storage.open(treeUri, fileName, mime, append)
            if (opened == null && append) {
                // 提供方不支持追加写：退回从头下，进度如实归零（不假装续传成功）
                opened = storage.open(treeUri, fileName, mime, false)
            }
            val sink = opened ?: return fail(taskId, "无法写入下载目录")

            val body = res.body ?: run {
                sink.output.close()
                return fail(taskId, "服务端没有返回内容")
            }
            val totalFromServer = body.contentLength()
            val total = if (totalFromServer > 0L) sink.startOffset + totalFromServer else task.totalBytes
            var written = sink.startOffset
            var lastUi = written
            var lastSaved = written

            update(taskId) {
                it.copy(bytesDownloaded = written, totalBytes = total, fileName = fileName, error = null)
            }
            store.saveTasks(_tasks.value)

            body.byteStream().use { input ->
                sink.output.use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        // 每块都确认一次任务还在 RUNNING：暂停/删除要能立刻生效
                        val state = _tasks.value.firstOrNull { it.id == taskId }?.state
                        if (state != DownloadState.RUNNING) return
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        written += read
                        if (written - lastUi >= UI_STEP) {
                            lastUi = written
                            update(taskId) { it.copy(bytesDownloaded = written) }
                        }
                        if (written - lastSaved >= SAVE_STEP) {
                            lastSaved = written
                            update(taskId) { it.copy(bytesDownloaded = written) }
                            store.saveTasks(_tasks.value)
                        }
                    }
                    output.flush()
                }
            }

            update(taskId) {
                it.copy(
                    state = DownloadState.DONE,
                    bytesDownloaded = written,
                    totalBytes = maxOf(total, written),
                    fileName = fileName,
                    error = null,
                )
            }
            store.saveTasks(_tasks.value)
        }
    }

    private fun update(id: String, transform: (DownloadTask) -> DownloadTask) {
        _tasks.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    private fun fail(id: String, message: String) {
        update(id) { it.copy(state = DownloadState.FAILED, error = message) }
        store.saveTasks(_tasks.value)
    }

    private companion object {
        /** 诊断日志文件名：写在用户选定的下载目录根下 */
        const val DIAG_FILE = "playback-log.txt"
        const val BUFFER_SIZE = 64 * 1024
        const val UI_STEP = 128 * 1024L
        const val SAVE_STEP = 2L * 1024 * 1024
    }
}
