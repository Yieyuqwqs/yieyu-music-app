package com.yieyu.core.network.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import com.yieyu.core.domain.util.CleartextPolicy
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadFilesUsage
import com.yieyu.core.domain.repository.DownloadedFileInfo
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.util.HttpDefaults
import com.yieyu.core.domain.util.TextScan
import com.yieyu.core.domain.repository.DownloadRulesSettings
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.network.net.DataUsageTag
import com.yieyu.core.network.source.DirectPlayResolver
import com.yieyu.core.network.source.ResolveClient
import com.yieyu.core.network.source.ResolvedPlay
import java.io.IOException
import javax.inject.Inject
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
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

/** 下载引擎。设计取舍（都写在明处，不藏着）：并发可调（默认 1，上限 3）：设置里改，弱网建议保持 1；不支持后台被杀后继续：
 * 没有做前台服务，App 进程结束任务就停，重启后显示 PAUSED，用户点继续会从断点续传。 */
@Singleton
class DownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: OkHttpClient,
    private val resolver: ResolveClient,
    private val directResolver: DirectPlayResolver,
    private val store: DownloadStore,
    private val storage: SafStorage,
    private val settings: RemoteApiSettings,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _tasks = MutableStateFlow(DownloadRules.normalizeAfterRestart(store.loadTasks()))
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val _dirLabel = MutableStateFlow(store.loadDirLabel())
    val dirLabel: StateFlow<String?> = _dirLabel.asStateFlow()

    val hasTargetDir: Boolean get() = store.loadTargetUri() != null

    /** 下载音质偏好（与播放音质解耦，默认 320k）；入队未指定档位时消费它 */
    private val _downloadQuality = MutableStateFlow(store.loadDownloadQuality())
    val downloadQuality: StateFlow<AudioQuality> = _downloadQuality.asStateFlow()

    fun setDownloadQuality(quality: AudioQuality) {
        _downloadQuality.value = quality
        store.saveDownloadQuality(quality)
    }

    /** 下载规则（命名/并发/仅 WiFi）：设置页改、引擎领取任务时读，同一份落盘 */
    private val _downloadRules = MutableStateFlow(store.loadDownloadRules())
    val downloadRules: StateFlow<DownloadRulesSettings> = _downloadRules.asStateFlow()

    fun setDownloadRules(rules: DownloadRulesSettings) {
        val normalized = rules.normalized()
        _downloadRules.value = normalized
        store.saveDownloadRules(normalized)
        // 放宽并发/关掉仅 WiFi 后，排队任务立刻能开跑，不等下次入队
        ensureWorker()
    }

    private val workerLock = Any()
    private val workers = mutableSetOf<Job>()

    /** 每个任务的运行代次。暂停/删除/重新领取都会让代次 +1，旧的下载循环凭代次发现自己已经过期并停下——否则「
     * 暂停后立刻继续」会让新旧两个循环同时写同一个文件。 */
    private val generations = HashMap<String, Int>()

    private fun bumpGeneration(id: String): Int = synchronized(generations) {
        val next = (generations[id] ?: 0) + 1
        generations[id] = next
        next
    }

    private fun isCurrent(id: String, generation: Int): Boolean =
        synchronized(generations) { generations[id] == generation } &&
            _tasks.value.firstOrNull { it.id == id }?.state == DownloadState.RUNNING

    init {
        // 上次没收完的任务：不自动开跑，等用户决定（避免一打开 App 就偷跑流量）
        store.saveTasks(_tasks.value)
        // 仅 WiFi 时被网络挡住的排队任务：WiFi 一回来自动续跑（ACCESS_NETWORK_STATE 已声明）
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager
            cm?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = ensureWorker()
                override fun onCapabilitiesChanged(
                    network: Network,
                    caps: NetworkCapabilities,
                ) = ensureWorker()
            })
        }
    }

    /** 仅 WiFi·有线规则下当前网络是否放行；查不到网络能力时不放行（宁可等，也不偷跑流量） */
    private fun networkAllowed(): Boolean {
        val caps = (context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager)?.let { manager ->
            manager.activeNetwork?.let { manager.getNetworkCapabilities(it) }
        }
        return !_downloadRules.value.wifiOnly || caps?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } == true
    }

    fun setTargetDir(treeUri: String?, label: String?) {
        val cleanLabel = label?.trim()?.take(200)?.takeIf { it.isNotEmpty() }
        store.saveTargetDir(treeUri, cleanLabel)
        _dirLabel.value = cleanLabel
    }

    fun enqueue(songs: List<Song>, quality: AudioQuality?): Int {
        // 未指定档位 = 用下载音质偏好（与播放音质无关，播放切档不影响下载）
        val effectiveQuality = quality ?: _downloadQuality.value
        val now = System.currentTimeMillis()
        var added = 0
        // 去重判断和插入必须在同一次 update 里：先读快照再插入，
        // 并发入队会把同一首歌加两遍（重复 id 让列表 key 撞车）。
        _tasks.update { list ->
            val toAdd = songs
                .distinctBy { it.source to it.id }
                .filter { DownloadRules.shouldEnqueue(list, it, effectiveQuality) }
            added = toAdd.size
            list + toAdd.map { song ->
                DownloadTask(
                    id = DownloadRules.taskId(song, effectiveQuality),
                    song = song,
                    quality = effectiveQuality,
                    state = DownloadState.QUEUED,
                    createdAt = now,
                )
            }
        }
        added.takeUnless { it == 0 } ?: return 0
        store.saveTasks(_tasks.value)
        ensureWorker()
        return added
    }

    fun pause(id: String) {
        bumpGeneration(id)
        transition(id, setOf(DownloadState.RUNNING, DownloadState.QUEUED)) {
            it.copy(state = DownloadState.PAUSED)
        }
        store.saveTasks(_tasks.value)
    }

    fun resume(id: String) {
        transition(id, setOf(DownloadState.PAUSED, DownloadState.FAILED)) {
            it.copy(state = DownloadState.QUEUED, error = null)
        }
        store.saveTasks(_tasks.value)
        ensureWorker()
    }

    /** 状态转移表：当前状态在 [from] 集合内才变换，否则原样保留 */
    private fun transition(
        id: String,
        from: Set<DownloadState>,
        transform: (DownloadTask) -> DownloadTask,
    ) = update(id) { task ->
        task.takeIf { it.state in from }?.let(transform) ?: task
    }

    fun retry(id: String) = resume(id)

    fun remove(id: String) {
        bumpGeneration(id)
        _tasks.update { list -> list.filterNot { it.id == id } }
        store.saveTasks(_tasks.value)
    }

    fun clearFinished() {
        _tasks.update { list -> list.filter { it.state != DownloadState.DONE } }
        store.saveTasks(_tasks.value)
    }

    /** 下载文件真实占用：以 SAF 目录里与任务 fileName 对得上的文件大小为准（任务记录的
     * bytesDownloaded 可能与磁盘脱节，如文件被用户手动删了）。 */
    fun downloadFilesUsage(): DownloadFilesUsage {
        val tasks = _tasks.value
        val active = tasks.count { it.isActive }
        val finished = tasks.count { it.state == DownloadState.DONE }
        return diskFilesByName()?.let { onDisk ->
            val matched = tasks.mapNotNull { task -> task.fileName?.let { onDisk[it] } }
            DownloadFilesUsage(
                bytes = matched.sumOf { it.sizeBytes },
                fileCount = matched.size,
                activeCount = active,
                finishedCount = finished,
            )
        } ?: DownloadFilesUsage(
            bytes = tasks.sumOf { it.bytesDownloaded.coerceAtLeast(0L) },
            fileCount = tasks.count { it.fileName != null },
            activeCount = active,
            finishedCount = finished,
        )
    }

    /** 每个任务的真实文件状态：存在/缺失/未知三态分明（见 DownloadedFileInfo） */
    fun downloadedFiles(): List<DownloadedFileInfo> {
        val onDisk = diskFilesByName()
        return _tasks.value.map { task ->
            val child = task.fileName?.let { onDisk?.get(it) }
            DownloadedFileInfo(
                taskId = task.id,
                fileName = task.fileName,
                exists = child != null,
                sizeBytes = when {
                    onDisk == null -> null
                    child != null -> child.sizeBytes
                    else -> 0L
                },
                documentUri = child?.uri?.toString(),
            )
        }
    }

    /** 删除指定任务的文件并移除任务。只动已完成/失败：排队/下载中/暂停的文件正在写或等续传，
     * 批量清理混进来也跳过。删文件失败的任务保留（不假装删掉了），返回实际删除数。 */
    fun deleteDownloadFiles(ids: Collection<String>): Int {
        val wanted = ids.toSet()
        val targets = _tasks.value.filter { task ->
            task.id in wanted &&
                (task.state == DownloadState.DONE || task.state == DownloadState.FAILED)
        }
        val treeUri = store.loadTargetUri()?.let { Uri.parse(it) }
        val deletedIds = targets.filter { task ->
            val name = task.fileName
            // 没选目录时文件在哪无从下手：保留任务，不假装删掉了
            name == null || (treeUri != null && storage.delete(treeUri, name))
        }.map { it.id }.toSet()
        // 空集合自然流过：没删掉任何任务就不动列表、不落盘
        deletedIds.takeIf { it.isNotEmpty() }?.let { ids ->
            _tasks.update { list -> list.filterNot { it.id in ids } }
            store.saveTasks(_tasks.value)
        }
        return deletedIds.size
    }

    /** SAF 目录清单按文件名索引；没选目录/查不到返回 null（未知 ≠ 空） */
    private fun diskFilesByName(): Map<String, SafStorage.ChildFile>? {
        val treeUri = store.loadTargetUri()?.let { Uri.parse(it) } ?: return null
        val children = storage.listChildFiles(treeUri) ?: return null
        // 重名保留较大的一份（提供方自动改名后理论上不该重名）
        return children.groupBy { it.name }
            .mapValues { (_, same) -> same.maxBy { it.sizeBytes } }
    }

    /** 删除已完成下载的文件并移除任务。只动 DONE：排队/下载中/暂停/失败的文件（正在写的、等续传的）一律保留，
     * 避免「清理」把半首歌删掉。 */
    fun deleteFinishedFiles(): Int =
        deleteDownloadFiles(
            _tasks.value.filter { it.state == DownloadState.DONE }.map { it.id },
        )

    // ------------------------------------------------------------ 内部

    private fun ensureWorker() {
        synchronized(workerLock) {
            workers.removeAll { !it.isActive }
            val wanted = _downloadRules.value.maxConcurrent
            while (workers.size < wanted) {
                lateinit var job: Job
                job = scope.launch {
                    try {
                        while (networkAllowed()) {
                            val claimed = claimNext() ?: break
                            try {
                                runTask(claimed)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                fail(claimed.id, e.message ?: "下载失败")
                            }
                        }
                    } finally {
                        synchronized(workerLock) { workers.remove(job) }
                    }
                }
                workers += job
            }
        }
    }

    /** 原子领取队首 QUEUED 任务（并发 worker 不会领到同一首）；无可领返回 null */
    private fun claimNext(): DownloadTask? {
        var claimed: DownloadTask? = null
        _tasks.update { list ->
            // CAS 竞争失败时 update 会重跑 lambda：每轮先清残留，
            // 否则首轮领到的任务在次轮已不在队首、却仍被当作领取成功返回
            claimed = null
            list.indexOfFirst { it.state == DownloadState.QUEUED }
                .takeIf { it >= 0 }?.let { index ->
                    val task = list[index]
                        .copy(state = DownloadState.RUNNING, error = null)
                    claimed = task
                    list.toMutableList().also { it[index] = task }
                } ?: list
        }
        return claimed
    }

    private enum class Outcome { DONE, FAILED, ABORTED, RETRY_FALLBACK, RESTART_FROM_ZERO }

    private suspend fun runTask(task: DownloadTask) {
        val taskId = task.id
        val generation = bumpGeneration(taskId)

        val treeUri = store.loadTargetUri()?.let { Uri.parse(it) }
            ?: return fail(taskId, generation, DownloadRepository.MSG_NO_DOWNLOAD_DIR)

        // 与播放同一条链：先平台直连（酷狗/哔哩/汽水/QQ 登录态），失败再走解析网关。直连对这首歌无能为力（返回
        // null）或失败时不直接判死，网关还有机会；两条都失败时把两个原因都留给用户。
        var directError: String? = null
        val resolved = try {
            val direct = try {
                directResolver.resolveDirect(task.song, task.quality)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                directError = e.message
                null
            }
            direct ?: resolver.resolve(
                task.song.source,
                task.song.id,
                task.quality,
                task.song.title,
                task.song.artist,
                task.song.durationMs / 1000L,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val gatewayError = e.message ?: "获取下载地址失败"
            return fail(
                taskId,
                generation,
                directError?.let { "直连：$it；网关：$gatewayError" } ?: gatewayError,
            )
        }
        isCurrent(taskId, generation).takeUnless { it }?.let { _ -> return }
        // 加密直链下下来也是播不了的文件，如实失败而不是存一个坏文件标 DONE
        resolved.encrypted.takeIf { it }?.let { _ ->
            return fail(taskId, generation, "这首歌的直链是加密的（带 ekey），下载下来也无法播放")
        }

        // 已有文件名就沿用（续传要对上同一个文件）；新任务按实际音质命名
        val fileName = task.fileName
            ?: DownloadRules.fileName(
                task.song, resolved.quality, resolved.url,
                _downloadRules.value.nameTemplate,
            )
        updateIfCurrent(taskId, generation) {
            it.copy(fileName = fileName, actualQuality = resolved.quality)
        }

        val urls = buildList {
            add(resolved.url)
            // 同流备用 CDN 链（哔哩 backupUrl，https）：主链拉不动直接切，带同一套 headers
            resolved.backupUrl?.takeIf { it != resolved.url }?.let { add(it) }
            // https 升级版拉不动时的回退：本地/局域网 http 自动放行，
            // 公网 http 仅当用户已显式允许明文（CleartextGuard 同样会把关）
            resolved.fallbackUrl
                ?.takeIf { !CleartextPolicy.shouldBlockUrl(it, settings.allowCleartext()) }
                ?.let { add(it) }
        }
        for ((index, url) in urls.withIndex()) {
            val hasFallback = index < urls.lastIndex
            when (downloadOnce(task, generation, treeUri, url, fileName, resolved, false, hasFallback)) {
                Outcome.DONE, Outcome.FAILED, Outcome.ABORTED -> return
                Outcome.RETRY_FALLBACK -> Unit
                Outcome.RESTART_FROM_ZERO -> {
                    // 提供方不支持追加写：用同一地址、不带 Range 从头下一次
                    when (downloadOnce(task, generation, treeUri, url, fileName, resolved, true, hasFallback)) {
                        Outcome.DONE, Outcome.FAILED, Outcome.ABORTED -> return
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun downloadOnce(
        task: DownloadTask,
        generation: Int,
        treeUri: Uri,
        url: String,
        fileName: String,
        resolved: ResolvedPlay,
        restartFromZero: Boolean,
        hasFallback: Boolean,
    ): Outcome {
        val taskId = task.id
        val existing = 0L.takeIf { restartFromZero }
            ?: storage.existingSize(treeUri, fileName) ?: 0L

        // 文件已经完整在目录里（上次下完但状态没存上）：直接标完成，别再发 Range 撞 416
        val knownTotal = _tasks.value.firstOrNull { it.id == taskId }?.totalBytes ?: 0L
        (!restartFromZero && existing > 0L && knownTotal > 0L &&
            existing >= knownTotal).takeIf { it }?.let { _ ->
            markDone(taskId, generation, existing, knownTotal, fileName, resolved)
            return Outcome.DONE
        }

        val builder = Request.Builder()
            .url(url)
            // 流量归类标记：下载按歌曲平台计，域名猜不出类别
            .tag(
                DataUsageTag::class.java,
                DataUsageTag(task.song.source.apiValue, DataCategory.DOWNLOAD),
            )
            .get()
            .header("User-Agent", HttpDefaults.USER_AGENT)
        // 直连直链可能认 Referer（哔哩 dash 音频流缺了回 403）
        resolved.headers.forEach { (name, value) -> builder.header(name, value) }
        existing.takeIf { it > 0L }
            ?.let { builder.header("Range", "bytes=$it-") }

        val response = try {
            client.newCall(builder.build()).execute()
        } catch (e: IOException) {
            hasFallback.takeIf { it }?.let { return Outcome.RETRY_FALLBACK }
            fail(taskId, generation, "网络错误：${e.message ?: "未知"}")
            return Outcome.FAILED
        } catch (e: IllegalArgumentException) {
            fail(taskId, generation, "下载地址不合法")
            return Outcome.FAILED
        }

        response.use { res ->
            // Range 超出文件长度 = 本地这份已经是全量
            (res.code == 416 && existing > 0L).takeIf { it }?.let { _ ->
                markDone(taskId, generation, existing, maxOf(knownTotal, existing), fileName, resolved)
                return Outcome.DONE
            }
            res.isSuccessful.takeUnless { it }?.let { _ ->
                (hasFallback && res.code in FALLBACK_HTTP_CODES)
                    .takeIf { it }?.let { _ -> return Outcome.RETRY_FALLBACK }
                fail(taskId, generation, "下载失败：HTTP ${res.code}")
                return Outcome.FAILED
            }
            // 暂停/删除可能发生在解析和建连期间：打开文件（会截断）之前再确认一次
            isCurrent(taskId, generation).takeUnless { it }
                ?.let { _ -> return Outcome.ABORTED }

            val contentType = res.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
            contentType?.takeIf { it in NON_AUDIO_TYPES }?.let {
                fail(taskId, generation, "服务端返回的不是音频（$it），可能是错误页")
                return Outcome.FAILED
            }

            val append = res.code == 206 && existing > 0L
            // 206 也要验起点：服务端若从 0 给，拼上去文件就损坏了
            parseContentRangeStart(res.header("Content-Range"))
                ?.takeIf { append && it != existing }?.let { rangeStart ->
                    fail(
                        taskId, generation,
                        "续传位置对不上（本地 $existing，服务端从 $rangeStart 给），已停止以免损坏文件",
                    )
                    return Outcome.FAILED
                }
            val startOffset = existing.takeIf { append } ?: 0L

            val mime = DownloadRules.mimeFor(fileName)
            // 追加写不被支持：绝不能拿着 206 的后半段去截断重写（那会存出半首歌标 DONE），
            // 必须不带 Range 重新请求全量。
            val sink = storage.open(treeUri, fileName, mime, append)
                ?: return append.takeIf { it }
                    ?.let { Outcome.RESTART_FROM_ZERO }
                    ?: run {
                        fail(
                            taskId, generation,
                            DownloadRepository.MSG_CANNOT_WRITE_DOWNLOAD_DIR,
                        )
                        Outcome.FAILED
                    }
            (sink.startOffset != startOffset).takeIf { it }?.let { _ ->
                sink.output.close()
                fail(taskId, generation, "本地文件大小已变化（期望 $startOffset，实际 ${sink.startOffset}），请重试")
                return Outcome.FAILED
            }

            val body = res.body ?: run {
                sink.output.close()
                fail(taskId, generation, "服务端没有返回内容")
                return Outcome.FAILED
            }
            val contentLength = body.contentLength()
            val rangeTotal = parseContentRangeTotal(res.header("Content-Range"))
            val total = when {
                rangeTotal != null && rangeTotal > 0L -> rangeTotal
                contentLength > 0L -> startOffset + contentLength
                else -> 0L // 未知就如实未知，不拿上次的旧 total 冒充
            }
            var written = sink.startOffset
            var lastUi = written
            var lastSaved = written

            updateIfCurrent(taskId, generation) {
                it.copy(bytesDownloaded = written, totalBytes = total, fileName = fileName, error = null)
            }
            store.saveTasks(_tasks.value)

            try {
                body.byteStream().use { input ->
                    sink.output.use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var read = 0
                        // 每块都确认一次代次：暂停/删除要能立刻生效，
                        // 且旧循环不能在新一轮开始后继续写（代次与读完两道 break 吸收进 while；
                        // 代次失效退出后由下方 isCurrent 护栏回 ABORTED，已写部分保留口径不变）
                        while (isCurrent(taskId, generation) &&
                            input.read(buffer).also { read = it } > 0
                        ) {
                            output.write(buffer, 0, read)
                            written += read
                            lastUi = checkpoint(written, lastUi, UI_STEP) {
                                updateIfCurrent(taskId, generation) {
                                    it.copy(bytesDownloaded = written)
                                }
                            }
                            lastSaved = checkpoint(written, lastSaved, SAVE_STEP) {
                                updateIfCurrent(taskId, generation) {
                                    it.copy(bytesDownloaded = written)
                                }
                                store.saveTasks(_tasks.value)
                            }
                        }
                        output.flush()
                    }
                }
            } catch (e: IOException) {
                if (!isCurrent(taskId, generation)) return Outcome.ABORTED
                // 还没写进任何新字节就断了、且有 http 回退地址：值得换地址试一次
                hasFallback.takeIf { it && written == startOffset }
                    ?.let { return Outcome.RETRY_FALLBACK }
                fail(taskId, generation, "下载中断：${e.message ?: "网络错误"}（已下载部分保留，可继续）")
                return Outcome.FAILED
            }

            if (!isCurrent(taskId, generation)) return Outcome.ABORTED
            // 流提前结束 ≠ 下完了：以前这里直接标 DONE，半首歌冒充完整文件
            listOfNotNull(
                "服务端返回了空文件".takeIf { written <= 0L },
                "下载不完整（$written / $total 字节），点继续可续传"
                    .takeIf { total > 0L && written < total },
            ).firstOrNull()?.let { message ->
                fail(taskId, generation, message)
                return Outcome.FAILED
            }
            markDone(taskId, generation, written, maxOf(total, written), fileName, resolved)
            return Outcome.DONE
        }
    }

    private fun markDone(
        taskId: String,
        generation: Int,
        written: Long,
        total: Long,
        fileName: String,
        resolved: ResolvedPlay,
    ) {
        updateIfCurrent(taskId, generation) {
            it.copy(
                state = DownloadState.DONE,
                bytesDownloaded = written,
                totalBytes = total,
                fileName = fileName,
                actualQuality = resolved.quality,
                error = null,
            )
        }
        store.saveTasks(_tasks.value)
    }

    private fun parseContentRangeStart(header: String?): Long? =
        header?.let { contentRangeParts(it)?.first?.toLongOrNull() }

    private fun parseContentRangeTotal(header: String?): Long? =
        header?.let { contentRangeParts(it)?.second?.toLongOrNull() }

    /**
     * Content-Range 头里的 (起始, 总量) 原文：bytes 空白 起-止/总量，
     * 大小写不敏感，总量可为 *（转 Long 时自然为 null）。逐处 bytes 试，
     * 形态不成立试下一处。
     */
    private fun contentRangeParts(header: String): Pair<String, String>? =
        generateSequence(TextScan.indexOfIgnoreCase(header, "bytes")) { previous ->
            TextScan.indexOfIgnoreCase(header, "bytes", previous + 1)
        }.takeWhile { it >= 0 }
            .firstNotNullOfOrNull { contentRangeAt(header, it + "bytes".length) }

    private fun contentRangeAt(header: String, start: Int): Pair<String, String>? {
        val rangeStart = TextScan.skipSpaces(header, start)
        val startEnd = TextScan.runEnd(header, rangeStart, TextScan::isDigit)
        val endEnd = TextScan.runEnd(header, startEnd + 1, TextScan::isDigit)
        val totalStart = endEnd + 1
        val totalEnd = TextScan.runEnd(header, totalStart, TextScan::isDigit)
        val total = when {
            totalEnd > totalStart -> header.substring(totalStart, totalEnd)
            totalStart < header.length && header[totalStart] == '*' -> "*"
            else -> ""
        }
        val valid = rangeStart > start && startEnd > rangeStart &&
            startEnd < header.length && header[startEnd] == '-' &&
            endEnd > startEnd + 1 && endEnd < header.length &&
            header[endEnd] == '/' && total.isNotEmpty()
        return (header.substring(
            minOf(rangeStart, header.length), minOf(startEnd, header.length),
        ) to total).takeIf { valid }
    }

    private fun update(id: String, transform: (DownloadTask) -> DownloadTask) {
        _tasks.update { list ->
            list.map { task -> task.takeIf { it.id == id }?.let(transform) ?: task }
        }
    }

    /** 进度检查点：距上次达到 [step] 才执行 [action] 并推进标记 */
    private fun checkpoint(
        written: Long,
        last: Long,
        step: Long,
        action: () -> Unit,
    ): Long = written.takeIf { it - last >= step }?.also { action() } ?: last

    /** 代次+RUNNING 判定与写入同在一次 CAS 更新里：先查 isCurrent 再写，
     * 中间被暂停/删除/重新领取时旧循环的进度与 DONE 会盖掉新状态。 */
    private fun updateIfCurrent(id: String, generation: Int, transform: (DownloadTask) -> DownloadTask) {
        _tasks.update { list ->
            val generationCurrent =
                synchronized(generations) { generations[id] == generation }
            when {
                !generationCurrent -> list
                else -> list.map { task ->
                    when {
                        task.id == id &&
                            task.state == DownloadState.RUNNING -> transform(task)
                        else -> task
                    }
                }
            }
        }
    }

    private fun fail(id: String, message: String) {
        transition(id, setOf(DownloadState.RUNNING, DownloadState.QUEUED)) {
            it.copy(state = DownloadState.FAILED, error = message)
        }
        store.saveTasks(_tasks.value)
    }

    private fun fail(id: String, generation: Int, message: String) {
        // 与 updateIfCurrent 同一原子判定：旧循环的失败不能把
        // 已暂停后重新排队（QUEUED）的新一轮标成 FAILED
        updateIfCurrent(id, generation) {
            it.copy(state = DownloadState.FAILED, error = message)
        }
        store.saveTasks(_tasks.value)
    }

    private companion object {
        /** 诊断日志文件名：写在用户选定的下载目录根下 */
        const val BUFFER_SIZE = 64 * 1024
        const val UI_STEP = 128 * 1024L
        const val SAVE_STEP = 2L * 1024 * 1024
        val FALLBACK_HTTP_CODES = setOf(403, 404, 410, 451)
        val NON_AUDIO_TYPES = setOf(
            "text/html", HttpDefaults.MIME_APPLICATION_JSON,
            HttpDefaults.MIME_TEXT_PLAIN, "application/xml", "text/xml",
        )
    }
}
