package com.yieyu.core.player.playback

import android.util.Log
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.usecase.CrossSourceFinder
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.domain.model.SmartCachePolicy
import com.yieyu.core.player.OfflineAudioCache
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 缓存里的一条直链 */
data class CachedUrl(
    val url: String,
    val headers: Map<String, String>,
    /** 绝对过期时间（ms）；null 表示服务端没给，按 [UrlResolver.SAFE_TTL_MS] 兜底 */
    val expiresAtMs: Long?,
    /** 这条直链可能加密（服务端回了 ekey）；只用于失败时的文案，不阻止播放 */
    val encrypted: Boolean = false,
    /** 入缓存时刻：兜底 TTL 从这里算，不能每次 peek 用当前时间重算（那样永远不过期） */
    val cachedAtMs: Long = System.currentTimeMillis(),
    val fallbackUrl: String? = null,
    val actualQuality: AudioQuality? = null,
    /**
     * 这条直链实际来自哪个平台。跨平台换源时与歌曲自己的平台不同，
     * 界面据此如实标注（不冒充原平台）；普通解析等于歌曲平台。
     */
    val actualSource: MusicPlatform? = null,
    /** 换源说明（原平台为何没播成、换到了哪）；没换源为 null */
    val sourceSwitchNote: String? = null,
)

/**
 * 播放地址缓存：LRU + TTL + single-flight。
 *
 * 为什么要有这一层：
 * 1. 直链有寿命（解析服务给 `_cacheTTL` / 网关给 `ext.expi`，通常十几分钟），过期必须重新解析；
 *    协议文档也要求「不要缓存直链超过 5 分钟」「不要跨设备分发」。
 * 2. 播放器每次 open 都会问地址（含 seek/重试），必须 O(1) 命中，不能让它等网络。
 * 3. 同一首歌可能被「预取」和「正在播」同时请求，single-flight 保证只打一次网络。
 *
 * 跨平台换源也落在这里：原平台解析失败（地区受限/试听拦截/无直连，
 * 都表现为解析通道抛错）时，按同名+同歌手+时长接近去其他已接入平台
 * 匹配同曲（[CrossSourceFinder] + SongMatcher 严格判定），匹配上就用
 * 候选歌曲走同一条解析通道链取链，结果带 [CachedUrl.actualSource]
 * 与说明标注。放在解析层而不是播放器错误处理里，是因为首曲解析、
 * 自动切歌预热、失败自愈重试都汇到这里，一处实现全路径受益；
 * 预取不换源（只是优化，不值得为下一首提前搜五个平台）。
 */
@Singleton
class UrlResolver @Inject constructor(
    private val provider: PlayUrlProvider,
    musicRepository: MusicRepository,
    /** 智能离线缓存：常听歌的本地文件，解析时优先/兜底（见 resolve） */
    private val offlineCache: OfflineAudioCache? = null,
) {

    /** 单测替身：不接跨平台换源（搜索恒空）、不接离线缓存 */
    internal constructor(provider: PlayUrlProvider) : this(
        provider,
        object : MusicRepository {
            override suspend fun search(
                keyword: String,
                page: Int,
                pageSize: Int,
                platform: MusicPlatform?,
            ): List<Song> = emptyList()

            override suspend fun getPlayUrl(
                songId: String,
                quality: AudioQuality,
                source: MusicPlatform,
            ) = throw IllegalStateException("test stub")

            override suspend fun getLyric(song: Song) =
                com.yieyu.core.domain.model.Lyric.EMPTY
        },
    )

    /** 总超时（单测可调小验证超时路径，生产恒为 [RESOLVE_TIMEOUT_MS]） */
    internal var resolveTimeoutMs: Long = RESOLVE_TIMEOUT_MS

    private val crossSourceFinder = CrossSourceFinder { platform, keyword ->
        musicRepository.search(keyword, page = 1, pageSize = 20, platform = platform)
    }

    /**
     * 换源查找结果缓存（songKey → 结果+时刻）：播放失败自愈会同音质重试
     * +逐档降档，每档解析失败都触发换源查找的话，同一首歌要搜五遍
     * 五个平台——既打网络又拖长失败恢复。缓存 10 分钟（含「没匹配到」
     * 的负结果），重试只复用候选逐个试解析，不重复搜索。
     */
    private val crossFindCache =
        object : LinkedHashMap<String, Pair<Long, CrossSourceFinder.Result>>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Pair<Long, CrossSourceFinder.Result>>?,
            ): Boolean = size > CROSS_CACHE_CAPACITY
        }

    @Synchronized
    private fun cachedCrossFind(songKey: String): CrossSourceFinder.Result? {
        val hit = crossFindCache[songKey] ?: return null
        if (System.currentTimeMillis() - hit.first > CROSS_CACHE_TTL_MS) {
            crossFindCache.remove(songKey)
            return null
        }
        return hit.second
    }

    @Synchronized
    private fun putCrossFind(songKey: String, result: CrossSourceFinder.Result) {
        crossFindCache[songKey] = System.currentTimeMillis() to result
    }

    private val cache = object : LinkedHashMap<String, CachedUrl>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedUrl>?): Boolean =
            size > CAPACITY
    }

    private class LockEntry {
        val mutex = Mutex()
        var refs = 0
    }

    private val locks = ConcurrentHashMap<String, LockEntry>()

    /** invalidate/clearAll 代次：在飞解析完成时若代次已变，不把失效条目写回缓存 */
    private val keyGenerations = ConcurrentHashMap<String, Long>()

    @Volatile
    private var clearGeneration = 0L

    /** 直链 → 请求头（DataSource 需要按解析后的 URL 取头，防 403） */
    private val headersByUrl = object : LinkedHashMap<String, Map<String, String>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean =
            size > CAPACITY * 2
    }

    @Synchronized
    fun headersFor(url: String): Map<String, String> = headersByUrl[url].orEmpty()

    /** 只查缓存，给播放器的 DataSource 用（绝不阻塞、绝不联网） */
    @Synchronized
    fun peek(key: String): CachedUrl? {
        val hit = cache[key]
        if (hit != null) {
            if (isExpired(hit, System.currentTimeMillis())) {
                cache.remove(key)
                headersByUrl.remove(hit.url)
                return offlinePeekLocked(key)
            }
            return hit
        }
        return offlinePeekLocked(key)
    }

    /**
     * 离线缓存命中（peek 路径）：键形如 NETEASE|123|HIGH。
     * 缓存音质不低于请求档才直接给本地文件；低档不给——
     * DataSource 拿不到会走 warmUp→resolve，那边联网取高档、
     * 失败再用低档缓存兜底，不悄悄降音质。
     */
    private fun offlinePeekLocked(key: String): CachedUrl? {
        val store = offlineCache ?: return null
        val parts = key.split('|')
        if (parts.size < 3) return null
        val requested = AudioQuality.entries.firstOrNull { it.name == parts.last() }
            ?: return null
        // id 本身可能含 |（哔哩多P 带 # 不带 |，但防御性地拼回中间段）
        val songId = parts.subList(1, parts.size - 1).joinToString("|")
        val entry = store.entryForKey(parts[0], songId) ?: return null
        if (!SmartCachePolicy.preferCached(entry.quality, requested)) return null
        return offlineCachedUrl(entry) ?: return null
    }

    /** 离线条目 → CachedUrl（文件不在了返回 null，不给假地址） */
    private fun offlineCachedUrl(
        entry: com.yieyu.core.domain.model.SmartCacheEntry,
    ): CachedUrl? {
        val store = offlineCache ?: return null
        val file = store.fileFor(entry)
        if (!file.isFile || file.length() <= 0L) return null
        return CachedUrl(
            url = file.toURI().toString(),
            headers = emptyMap(),
            expiresAtMs = null,
            actualQuality = entry.quality,
            actualSource = entry.song.source,
            sourceSwitchNote = "已用智能离线缓存（${entry.quality.label}），断网也能播",
        )
    }

    /**
     * 解析（命中缓存直接返回）。同一 key 并发只打一次网络。
     *
     * [allowCrossSource]：原平台解析失败时是否自动跨平台换源。
     * 正在播/切歌预热/失败自愈传 true；预取传 false。
     */
    suspend fun resolve(
        song: Song,
        quality: AudioQuality,
        force: Boolean = false,
        allowCrossSource: Boolean = true,
    ): CachedUrl {
        // 键带平台：网易云与 QQ 同数字 id 不能命中对方的直链
        val key = keyOf("${song.source.name}|${song.id}", quality)
        if (!force) peek(key)?.let { return it }
        // 智能离线缓存音质达标时直接用本地文件。force（失败自愈重解析）
        // 例外：force 的前提就是「上次拿到的播不动」，若上次正是这个
        // 缓存文件（损坏/占位音频/加密流被缓存），再优先返回它会让
        // 自愈链每一档都撞回同一个坏文件、永远绕不开。force 先联网，
        // 联网失败仍有下面的离线兜底，不丢断网可播。
        if (!force) {
            offlineCache?.entryFor(song)
                ?.takeIf { SmartCachePolicy.preferCached(it.quality, quality) }
                ?.let { entry ->
                    offlineCachedUrl(entry)?.let {
                        logInfo("resolve offline-cache hit platform=${song.source.name} " +
                                "quality=${quality.name} cachedQuality=${entry.quality.name}",
                        )
                        return it
                    }
                }
        }
        val startedAt = System.currentTimeMillis()
        val genAtStart = clearGeneration
        val keyGenAtStart = keyGenerations[key] ?: 0L

        val entry = synchronized(locks) {
            locks.getOrPut(key) { LockEntry() }.also { it.refs++ }
        }
        try {
            // 解析总超时（含等 single-flight 锁 + 通道链 + 跨平台换源）：
            // 通道链自身有 18 秒预算（AppModule），这里再封顶换源段
            // （并行搜五平台 + 最多 3 个候选逐个走链），点歌最迟
            // RESOLVE_TIMEOUT_MS 给出结果或带通道明细的失败，
            // 不让「缓冲中」无限持续。超时转成普通失败异常上抛，
            // 播放器据此显示原因+重试；父协程取消仍原样上抛。
            return withTimeout(resolveTimeoutMs) {
            entry.mutex.withLock {
                val hit = peek(key)
                // force 时离线文件条目不算「刚刷新过」：peek 每次现造
                // CachedUrl、cachedAtMs 恒为当前时刻，不排除 file: 会
                // 把上面的 force 绕行又堵回去
                if (hit != null && (!force ||
                        (hit.cachedAtMs >= startedAt && !hit.url.startsWith("file:"))
                    )
                ) {
                    // 非 force 命中直接用；force 时若等待期间别人刚刷新过，也不用再打一次
                    return@withLock hit
                }
                val cached = try {
                    val resolved: ResolvedSource = provider.resolve(song, quality)
                    CachedUrl(
                        url = resolved.url,
                        headers = resolved.headers,
                        expiresAtMs = resolved.expiresAtMs,
                        encrypted = resolved.encrypted,
                        fallbackUrl = resolved.fallbackUrl,
                        actualQuality = resolved.actualQuality,
                        actualSource = song.source,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logWarn(LogRedactor.redact(
                            "resolve provider fail platform=${song.source.name} " +
                                "quality=${quality.name} force=$force " +
                                "error=${e.javaClass.simpleName}: ${e.message}",
                        ),
                    )
                    // 联网解析失败先看离线缓存兜底（低档缓存也用，
                    // 实际音质如实标注）：断网时常听歌照样能播
                    offlineCache?.entryFor(song)?.let { entry ->
                        offlineCachedUrl(entry)?.let { return@withLock it }
                    }
                    // 原平台解析失败（地区受限/试听拦截/无直连都汇到这里）：
                    // 自动跨平台匹配同曲换源；换不到把原因并进原错误如实抛
                    if (!allowCrossSource) throw e
                    crossSourceResolve(song, quality, e) ?: throw e
                }
                // 解析期间被 invalidate/clearAll：结果可以给调用方用，但不能写回缓存复活
                if (genAtStart == clearGeneration &&
                    keyGenAtStart == (keyGenerations[key] ?: 0L)
                ) {
                    put(key, cached)
                }
                cached
            }
            }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            logWarn(
                "resolve timeout platform=${song.source.name} " +
                    "quality=${quality.name} budgetMs=$resolveTimeoutMs",
            )
            throw IllegalStateException(
                "解析超时（${resolveTimeoutMs / 1000} 秒内通道链与换源均未返回），" +
                    "检查网络后点重试",
                e,
            )
        } finally {
            synchronized(locks) {
                entry.refs--
                if (entry.refs <= 0) locks.remove(key, entry)
            }
        }
    }

    /**
     * 强制跨平台换源解析（不先试原平台）：直链拿到了但播放失败
     * （CDN 403/地区拦截在流上才暴露）时，播放器自愈链最后一步用。
     * 成功则写入原曲缓存键并返回；无可换候选/候选也失败返回 null。
     */
    suspend fun resolveViaCrossSource(song: Song, quality: AudioQuality): CachedUrl? {
        // 同样封顶：流失败自愈的最后一步也不能无限缓冲
        val cached = try {
            withTimeout(resolveTimeoutMs) {
                crossSourceResolve(song, quality, cause = null)
            }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            null
        } ?: return null
        put(keyOf("${song.source.name}|${song.id}", quality), cached)
        return cached
    }

    /**
     * 跨平台匹配同曲并逐个候选尝试解析。只自动用
     * [com.yieyu.core.domain.util.MatchAssessment.autoAcceptable] 的候选
     * （高置信，或仅缺时长没法校验）；中置信其余情况留给手动换源。
     * 全部失败时若 [cause] 非空，把换源结论并进它的消息再抛
     * （用户要知道「试过换源了」而不是只看到原平台的错）。
     */
    private suspend fun crossSourceResolve(
        song: Song,
        quality: AudioQuality,
        cause: Exception?,
    ): CachedUrl? {
        if (song.isLocalFile() || song.title.isBlank()) return null
        val songKey = "${song.source.name}|${song.id}"
        val found = cachedCrossFind(songKey) ?: try {
            crossSourceFinder.find(song).also { putCrossFind(songKey, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        // 自动换源最多试 3 个候选：再多就是拿播放恢复时间换成功率，不值
        val auto = found.candidates
            .filter { it.assessment.autoAcceptable }
            .take(MAX_AUTO_CROSS_TRIES)
        val tried = mutableListOf<String>()
        for (candidate in auto) {
            try {
                val resolved = provider.resolve(candidate.song, quality)
                val note = buildString {
                    append(song.source.label)
                    append(
                        if (cause == null) {
                            "播放失败，已换源："
                        } else {
                            "无法播放，已换源："
                        },
                    )
                    append(candidate.song.source.label)
                    if (candidate.assessment.downgrades.isNotEmpty()) {
                        append("（")
                        append(candidate.assessment.label)
                        append("）")
                    }
                }
                val cached = CachedUrl(
                    url = resolved.url,
                    headers = resolved.headers,
                    expiresAtMs = resolved.expiresAtMs,
                    encrypted = resolved.encrypted,
                    fallbackUrl = resolved.fallbackUrl,
                    actualQuality = resolved.actualQuality,
                    actualSource = candidate.song.source,
                    sourceSwitchNote = note,
                )
                // 候选自己的键也存一份：之后直接播候选版本不用再解析
                put(
                    keyOf(
                        "${candidate.song.source.name}|${candidate.song.id}",
                        quality,
                    ),
                    cached.copy(sourceSwitchNote = null),
                )
                return cached
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tried += "${candidate.song.source.label}：${e.message ?: "解析失败"}"
            }
        }
        if (cause != null && found.searchedPlatforms.isNotEmpty()) {
            val summary = when {
                auto.isEmpty() && found.candidates.isNotEmpty() ->
                    "其他平台有疑似同曲但置信不足，未自动换源，可在歌曲菜单手动换源"
                auto.isEmpty() ->
                    "已在${found.searchedPlatforms.joinToString("、") { it.label }}" +
                        "找过同名同歌手版本，未匹配到"
                else ->
                    "已尝试换源但均失败（${tried.joinToString("；")}）"
            }
            throw IllegalStateException("${cause.message ?: "解析失败"}；$summary", cause)
        }
        return null
    }

    /** [songKey] 形如 "NETEASE|123"，与 resolve 的键一致（带平台） */
    fun invalidate(songKey: String, quality: AudioQuality) {
        val key = keyOf(songKey, quality)
        keyGenerations.merge(key, 1L) { a, b -> a + b }
        put(key, null)
    }

    /** 清空全部直链缓存（设置页「清空播放链接缓存」用；直链本来就不该长期存着） */
    @Synchronized
    fun clearAll() {
        clearGeneration++
        cache.clear()
        headersByUrl.clear()
        // 不清 locks：在飞请求还握着旧锁，清掉会让新请求建新锁并行打两次网络。
        // 锁条目在 refs 归零时自回收，不会无界增长。
    }

    /** 当前缓存条数（设置页显示用） */
    @Synchronized
    fun size(): Int = cache.size

    /** 预取下一批（失败静默：预取只是优化，不该影响播放） */
    fun prefetch(scope: CoroutineScope, songs: List<Song>, quality: AudioQuality) {
        // 去重 + 上限：预取只是优化，不能一口气起一队协程打网络
        for (song in songs.distinctBy { "${it.source.name}|${it.id}" }.take(PREFETCH_MAX)) {
            scope.launch {
                try {
                    // 预取不换源：为下一首提前搜五个平台不值得，
                    // 真切到它解析失败时 resolve 会自动换
                    resolve(song, quality, allowCrossSource = false)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 预取失败静默
                }
            }
        }
    }

    @Synchronized
    fun put(key: String, value: CachedUrl?) {
        val old = cache[key]
        if (old != null && old.url != value?.url) headersByUrl.remove(old.url)
        if (value == null) {
            cache.remove(key)
        } else {
            cache[key] = value
            if (value.headers.isNotEmpty()) {
                headersByUrl[value.url] = value.headers
            } else {
                headersByUrl.remove(value.url)
            }
        }
    }

    internal fun isExpired(entry: CachedUrl, nowMs: Long): Boolean {
        // 智能离线缓存的本地文件没有直链寿命，不按 TTL 过期
        if (entry.url.startsWith("file:")) return false
        // 兜底上限从入缓存时刻算：服务端给多久都最多信 SAFE_TTL
        val deadline = minOf(entry.expiresAtMs ?: Long.MAX_VALUE, entry.cachedAtMs + SAFE_TTL_MS)
        return nowMs >= deadline
    }

    companion object {
        // runCatching：JVM 单测里 android.util.Log 是 Stub 会抛，
        // 日志绝不能成为解析失败的新原因
        private fun logInfo(message: String) {
            runCatching { Log.i(LogRedactor.PLAYBACK_LOG_TAG, message) }
        }

        private fun logWarn(message: String) {
            runCatching { Log.w(LogRedactor.PLAYBACK_LOG_TAG, message) }
        }

        const val CAPACITY = 64

        /**
         * 单次解析总超时（通道链 18 秒 + 换源余量）。
         * 超过即失败可见、可重试，绝不无限缓冲。
         */
        const val RESOLVE_TIMEOUT_MS = 28_000L

        /**
         * 兜底 TTL：即使服务端说 30 分钟，也只信 5 分钟。
         * 依据是协议文档「直链寿命几十分钟且与请求者相关，禁止缓存超过 5 分钟」。
         */
        const val SAFE_TTL_MS = 5 * 60 * 1000L

        const val PREFETCH_MAX = 4

        /** 自动换源单次最多尝试的候选数（上限防恢复链拖长） */
        const val MAX_AUTO_CROSS_TRIES = 3

        /** 换源查找结果缓存：容量与 TTL（负结果也缓存，防反复搜） */
        const val CROSS_CACHE_CAPACITY = 32
        const val CROSS_CACHE_TTL_MS = 10 * 60 * 1000L

        /** [songKey] 应带平台，如 "NETEASE|123" */
        fun keyOf(songKey: String, quality: AudioQuality): String = "$songKey|${quality.name}"
    }
}
