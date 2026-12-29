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
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.identityKey

/** 智能离线缓存引擎：常听歌（有效播放 ≥3 次）自动下载到[OfflineAudioCache]；播放仍联网优先，
 * 本地文件只在联网解析失败时兜底（见 UrlResolver 旧版口径，不优先本地）。 */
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
        started.takeIf { it }?.let { _ -> return }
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
        _settings.value = next
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putInt(KEY_LIMIT_MB, next.limitMb)
            .putString(KEY_NETWORK_POLICY, next.networkPolicy.name)
            .putString(KEY_QUALITY, next.quality.name)
            .apply()
        // 上限调小立刻淘汰到新上限（不等下一轮）
        scope.launch {
            evictOverLimit(next).takeIf { it > 0 }?.let { evicted ->
                _status.value = _status.value.copy(
                    message = "已按新上限淘汰 $evicted 首最久没听的缓存",
                )
            }
        }
        scheduleRound()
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
        _settings.value.enabled.takeUnless { it }?.let { _ ->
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
        roundMutex.tryLock().takeUnless { it }?.let { _ -> return }
        try {
            val settings = _settings.value
            (!manual && !settings.enabled).takeIf { it }?.let { _ -> return }
            refreshNetworkBlockReason()
            val blockReason = _status.value.networkBlockReason
            blockReason?.let { reason ->
                _status.value = _status.value.copy(
                    message = reason.takeIf { manual } ?: _status.value.message,
                )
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
                candidates.isEmpty().takeIf { it }?.let { _ ->
                    _status.value = _status.value.copy(
                        message = ("没有待缓存的常听歌（有效播放满 " +
                            "${SmartCachePolicy.MIN_PLAY_COUNT} 次才会自动缓存）")
                            .takeIf { manual } ?: _status.value.message,
                    )
                    return
                }
                var done = 0
                var lastError: String? = null
                // 每首前重判网络/开关：中途切到移动数据立刻停（两道 break 吸收进 while 条件，判定顺序不变）
                val candidateIter = candidates.iterator()
                while (candidateIter.hasNext() &&
                    (manual || _settings.value.enabled) &&
                    run {
                        refreshNetworkBlockReason()
                        _status.value.networkBlockReason == null
                    }
                ) {
                    val song = candidateIter.next()
                    _status.value = _status.value.copy(currentTitle = song.title)
                    val key = "${song.source.name}|${song.id}"
                    cacheOne(song, settings)?.let { error ->
                        lastError = error
                        failedAt[key] = System.currentTimeMillis()
                    } ?: run {
                        done++
                        evictOverLimit(settings)
                        // 平台只给低档时登记音质仍低于所选档：进 6 小时退避，自动轮次不反复重下同一首；
                        // 手动「立即缓存」清退避后可再试升级
                        store.entryForKey(song.source.name, song.id)
                            ?.takeIf {
                                SmartCachePolicy.preferCached(
                                    it.quality,
                                    settings.quality,
                                )
                            }
                            ?: run { failedAt[key] = System.currentTimeMillis() }
                    }
                }
                _status.value = _status.value.copy(
                    message = listOfNotNull(
                        done.takeIf { it > 0 }?.let { "已缓存 $it 首常听歌" },
                        lastError,
                    ).ifEmpty { listOf("本轮没有新缓存") }.joinToString("；"),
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
        resolved.encrypted.takeIf { it }?.let { _ ->
            return "「${song.title}」是加密/试听链，未缓存"
        }
        resolved.url.startsWith("http").takeUnless { it }?.let { _ ->
            return "「${song.title}」没有可下载的直链，未缓存"
        }
        val part = store.partFileFor(song)
        return withContext(Dispatchers.IO) {
            try {
                part.parentFile?.mkdirs()
                // 断点续传：已有 .part 带 Range 续下（见 SmartCacheDownloader）
                SmartCacheDownloader.download(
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
                // 登记失败也保留 .part：下轮 416 确认完整后重试登记
                "「${song.title}」下载不完整，未缓存"
                    .takeIf { entry == null }
                    .also { entry?.let { SmartCacheDownloader.clearMeta(part) } }
            } catch (e: CancellationException) {
                // 取消/失败都不删 .part：进度保留，下轮带 Range 续下
                throw e
            } catch (e: Exception) {
                "「${song.title}」缓存失败：${e.message ?: "网络错误"}"
            }
        }
    }

    private fun evictOverLimit(settings: SmartCacheSettings): Int {
        val plan = SmartCachePolicy.evictionPlan(store.entries.value, settings.limitBytes)
        return plan.takeIf { it.isNotEmpty() }
            ?.let { store.remove(it.map { entry -> entry.identityKey }) } ?: 0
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
