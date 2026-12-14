package com.yieyu.music

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.SmartCacheEntry
import com.yieyu.core.domain.model.SmartCacheNetworkPolicy
import com.yieyu.core.domain.model.SmartCachePolicy
import com.yieyu.core.domain.model.SmartCacheSettings
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.player.OfflineAudioCache
import com.yieyu.core.player.PlayUrlProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 智能离线缓存引擎：常听歌（有效播放 ≥3 次）自动下载到
 * [OfflineAudioCache]；播放仍联网优先，本地文件只在联网解析
 * 失败时兜底（见 UrlResolver 旧版口径，不优先本地）。
 *
 * 策略全部走 domain 纯逻辑 [SmartCachePolicy]：候选选择、网络判定
 * （仅 WiFi = 系统非计费标记）、超上限按最久没听淘汰。
 * 触发：启动、听歌统计变化（新歌变常听）、设置变化、网络恢复；
 * 单轮串行下载（一次一首，不抢播放带宽），失败 6 小时内不自动重试
 * （手动「立即缓存」可强制）。取链走与播放同一条 [PlayUrlProvider]
 * 链（直连/网关/自定义源），加密/试听链不缓存并如实记录原因。
 */
@Singleton
class SmartCacheManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: OfflineAudioCache,
    private val stats: ListeningStatsRepository,
    private val playUrlProvider: PlayUrlProvider,
) {
    data class Status(
        val running: Boolean = false,
        val currentTitle: String? = null,
        /** 最近一轮结果/失败原因（界面如实展示，不静默） */
        val message: String? = null,
        /** 网络策略拦截原因；null = 网络允许 */
        val networkBlockReason: String? = null,
    )

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<SmartCacheSettings> = _settings.asStateFlow()

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    val entries: StateFlow<List<SmartCacheEntry>> = store.entries

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val roundMutex = Mutex()
    private var started = false
    private var debounceJob: Job? = null

    /** 失败退避：身份键 → 失败时刻，自动轮次 6 小时内不重试同一首。
     *  手动 refreshNow 在界面线程 clear、轮次在 IO 线程读写，必须并发安全 */
    private val failedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduleRound()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
            scheduleRound()
    }

    /** 启动观察（MusicApp 调一次）：开关关时只挂观察不下载 */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager
            cm?.registerDefaultNetworkCallback(networkCallback)
        }
        scope.launch {
            // 常听集合变化才触发（统计每 30 秒结算一次，不能每次都跑轮次）
            stats.snapshot
                .map { snapshot ->
                    snapshot.songs
                        .filter { it.playCount >= SmartCachePolicy.MIN_PLAY_COUNT }
                        .map { "${it.song.source.name}|${it.song.id}" }
                        .toSet()
                }
                .distinctUntilChanged()
                .collect { scheduleRound() }
        }
        scheduleRound()
    }

    fun updateSettings(transform: (SmartCacheSettings) -> SmartCacheSettings) {
        val next = SmartCacheSettings.sanitize(transform(_settings.value))
        // 位置真值在 store：迁移成功前设置镜像保持旧位置，
        // 开关不先翻过去骗人；其余设置立即生效
        _settings.value = next.copy(storeInFilesDir = store.storeInFilesDir.value)
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putInt(KEY_LIMIT_MB, next.limitMb)
            .putString(KEY_NETWORK_POLICY, next.networkPolicy.name)
            .putString(KEY_QUALITY, next.quality.name)
            .apply()
        if (next.storeInFilesDir != store.storeInFilesDir.value) {
            migrateLocation(next.storeInFilesDir)
        }
        // 上限调小立刻淘汰到新上限（不等下一轮）
        scope.launch {
            val evicted = evictOverLimit(next)
            if (evicted > 0) {
                _status.value = _status.value.copy(
                    message = "已按新上限淘汰 $evicted 首最久没听的缓存",
                )
            }
        }
        scheduleRound()
    }

    /**
     * 存储位置迁移：与缓存轮次同锁串行（迁移中不下载、不淘汰），
     * IO 线程复制校验；成功才翻设置镜像，失败保留旧位置并如实报。
     */
    private fun migrateLocation(targetInFilesDir: Boolean) {
        scope.launch {
            roundMutex.withLock {
                _status.value = _status.value.copy(
                    message = if (targetInFilesDir) {
                        "正在把智能缓存迁移到应用专属空间…"
                    } else {
                        "正在把智能缓存迁移回缓存目录…"
                    },
                )
                val result = store.migrateTo(targetInFilesDir)
                _settings.value = _settings.value.copy(
                    storeInFilesDir = store.storeInFilesDir.value,
                )
                _status.value = _status.value.copy(message = result.message)
            }
            scheduleRound()
        }
    }

    /** 手动立即缓存：不受自动开关限制，但网络策略照样生效（不偷跑流量） */
    fun refreshNow() {
        failedAt.clear()
        scope.launch { runRound(manual = true) }
    }

    fun removeEntry(entry: SmartCacheEntry) {
        store.remove(listOf(entry.identityKey))
        _status.value = _status.value.copy(message = "已删除缓存「${entry.song.title}」")
    }

    fun clearAll() {
        val count = store.clearAll()
        _status.value = _status.value.copy(message = "已清空智能缓存（$count 首）")
    }

    private fun scheduleRound() {
        if (!_settings.value.enabled) {
            refreshNetworkBlockReason()
            return
        }
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(DEBOUNCE_MS)
            runRound(manual = false)
        }
    }

    private suspend fun runRound(manual: Boolean) {
        if (!roundMutex.tryLock()) return
        try {
            val settings = _settings.value
            if (!manual && !settings.enabled) return
            refreshNetworkBlockReason()
            val blockReason = _status.value.networkBlockReason
            if (blockReason != null) {
                if (manual) {
                    _status.value = _status.value.copy(message = blockReason)
                }
                return
            }
            _status.value = _status.value.copy(running = true)
            try {
                store.reconcile()
                evictOverLimit(settings)
                // 已缓存的常听歌刷新最近使用时间（淘汰不误伤还在听的）
                val snapshot = stats.snapshot.value
                val cachedKeys = store.entries.value.map { it.identityKey }.toSet()
                store.touch(
                    snapshot.songs
                        .filter { "${it.song.source.name}|${it.song.id}" in cachedKeys }
                        .map { "${it.song.source.name}|${it.song.id}" },
                    nowMs = System.currentTimeMillis(),
                )
                val now = System.currentTimeMillis()
                // 音质已达所选缓存档才算缓存完成；低于所选档的（如
                // 调高缓存音质后的旧 STANDARD）重新进候选升级重缓存
                val satisfiedKeys = store.entries.value
                    .filter {
                        SmartCachePolicy.preferCached(it.quality, settings.quality)
                    }
                    .map { it.identityKey }
                    .toSet()
                // 过期退避条目顺手清掉，表不随进程寿命无限长
                failedAt.entries.removeAll { now - it.value >= FAILURE_BACKOFF_MS }
                val candidates = SmartCachePolicy.candidates(snapshot, satisfiedKeys)
                    .filter { song ->
                        manual || (failedAt["${song.source.name}|${song.id}"]
                            ?.let { now - it >= FAILURE_BACKOFF_MS } ?: true)
                    }
                if (candidates.isEmpty()) {
                    _status.value = _status.value.copy(
                        message = if (manual) {
                            "没有待缓存的常听歌（有效播放满 " +
                                "${SmartCachePolicy.MIN_PLAY_COUNT} 次才会自动缓存）"
                        } else {
                            _status.value.message
                        },
                    )
                    return
                }
                var done = 0
                var lastError: String? = null
                for (song in candidates) {
                    // 每首前重判网络/开关：中途切到移动数据立刻停
                    if (!manual && !_settings.value.enabled) break
                    refreshNetworkBlockReason()
                    if (_status.value.networkBlockReason != null) break
                    _status.value = _status.value.copy(currentTitle = song.title)
                    val error = cacheOne(song, settings)
                    if (error == null) {
                        done++
                        evictOverLimit(settings)
                        // 平台只给低档时登记音质仍低于所选档：进 6 小时
                        // 退避，自动轮次不反复重下同一首；手动「立即
                        // 缓存」清退避后可再试升级
                        val committed =
                            store.entryForKey(song.source.name, song.id)
                        if (committed == null ||
                            !SmartCachePolicy.preferCached(
                                committed.quality,
                                settings.quality,
                            )
                        ) {
                            failedAt["${song.source.name}|${song.id}"] =
                                System.currentTimeMillis()
                        }
                    } else {
                        lastError = error
                        failedAt["${song.source.name}|${song.id}"] =
                            System.currentTimeMillis()
                    }
                }
                _status.value = _status.value.copy(
                    message = buildString {
                        if (done > 0) append("已缓存 $done 首常听歌")
                        if (lastError != null) {
                            if (isNotEmpty()) append("；")
                            append(lastError)
                        }
                        if (isEmpty()) append("本轮没有新缓存")
                    },
                )
            } finally {
                _status.value = _status.value.copy(running = false, currentTitle = null)
            }
        } finally {
            roundMutex.unlock()
        }
    }

    /** 缓存一首：取链 → 下载 .part → 校验完整 → 登记。失败返回人话原因 */
    private suspend fun cacheOne(song: Song, settings: SmartCacheSettings): String? {
        val resolved = try {
            playUrlProvider.resolve(song, settings.quality)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "「${song.title}」取链失败：${e.message ?: "未知错误"}"
        }
        if (resolved.encrypted) {
            return "「${song.title}」是加密/试听链，未缓存"
        }
        if (!resolved.url.startsWith("http")) {
            return "「${song.title}」没有可下载的直链，未缓存"
        }
        val part = store.partFileFor(song)
        return withContext(Dispatchers.IO) {
            try {
                part.parentFile?.mkdirs()
                downloadToFile(
                    url = resolved.url,
                    headers = resolved.headers,
                    target = part,
                    maxBytes = settings.limitBytes,
                )
                val entry = store.commit(
                    song = song,
                    quality = resolved.actualQuality ?: settings.quality,
                    nowMs = System.currentTimeMillis(),
                )
                if (entry == null) {
                    part.delete()
                    "「${song.title}」下载不完整，未缓存"
                } else {
                    null
                }
            } catch (e: CancellationException) {
                part.delete()
                throw e
            } catch (e: Exception) {
                part.delete()
                "「${song.title}」缓存失败：${e.message ?: "网络错误"}"
            }
        }
    }

    /**
     * 流式下载到文件：跟随重定向（≤5 跳）、带解析请求头防 403、
     * 超过空间上限直接中止（单首比上限还大缓存了也会被淘汰）。
     * Content-Length 已知时校验写满，未知时要求非空。
     */
    private fun downloadToFile(
        url: String,
        headers: Map<String, String>,
        target: java.io.File,
        maxBytes: Long,
    ) {
        var currentUrl = url
        var redirects = 0
        while (true) {
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw IllegalStateException("重定向没有目标地址")
                    if (++redirects > 5) throw IllegalStateException("重定向次数过多")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("服务器返回 $code")
                }
                val total = connection.contentLengthLong
                if (total > maxBytes) {
                    throw IllegalStateException("文件超过智能缓存空间上限")
                }
                var written = 0L
                connection.inputStream.use { input ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            written += count
                            if (written > maxBytes) {
                                throw IllegalStateException("文件超过智能缓存空间上限")
                            }
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (written <= 0L) throw IllegalStateException("下载到的是空文件")
                if (total > 0L && written < total) {
                    throw IllegalStateException("下载中断（$written/$total 字节）")
                }
                return
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun evictOverLimit(settings: SmartCacheSettings): Int {
        val plan = SmartCachePolicy.evictionPlan(store.entries.value, settings.limitBytes)
        if (plan.isEmpty()) return 0
        return store.remove(plan.map { it.identityKey })
    }

    private fun refreshNetworkBlockReason() {
        val (online, metered) = networkState()
        _status.value = _status.value.copy(
            networkBlockReason = SmartCachePolicy.networkBlockReason(
                _settings.value.networkPolicy,
                online,
                metered,
            ),
        )
    }

    /** (是否联网, 是否计费)：计费看系统 NOT_METERED 标记，与省流量模式同口径 */
    private fun networkState(): Pair<Boolean, Boolean> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return false to false
        val network = cm.activeNetwork ?: return false to false
        val caps = cm.getNetworkCapabilities(network) ?: return false to false
        val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val metered = online &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return online to metered
    }

    private fun loadSettings(): SmartCacheSettings = SmartCacheSettings.sanitize(
        SmartCacheSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            limitMb = prefs.getInt(KEY_LIMIT_MB, 512),
            networkPolicy = SmartCacheNetworkPolicy.fromName(
                prefs.getString(KEY_NETWORK_POLICY, null),
            ),
            quality = AudioQuality.entries.firstOrNull {
                it.name == prefs.getString(KEY_QUALITY, null)
            } ?: AudioQuality.HIGH,
            // 位置以 store 的持久化标记为准（单一事实来源）
            storeInFilesDir = store.storeInFilesDir.value,
        ),
    )

    private companion object {
        const val PREFS_NAME = "smart_cache"
        const val KEY_ENABLED = "enabled"
        const val KEY_LIMIT_MB = "limit_mb"
        const val KEY_NETWORK_POLICY = "network_policy"
        const val KEY_QUALITY = "quality"
        const val DEBOUNCE_MS = 3_000L
        const val FAILURE_BACKOFF_MS = 6 * 60 * 60 * 1000L
    }
}
