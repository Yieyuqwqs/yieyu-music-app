package com.yieyu.core.player.playback

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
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
)

/**
 * 播放地址缓存：LRU + TTL + single-flight。
 *
 * 为什么要有这一层：
 * 1. 直链有寿命（解析服务给 `_cacheTTL` / 网关给 `ext.expi`，通常十几分钟），过期必须重新解析；
 *    协议文档也要求「不要缓存直链超过 5 分钟」「不要跨设备分发」。
 * 2. 播放器每次 open 都会问地址（含 seek/重试），必须 O(1) 命中，不能让它等网络。
 * 3. 同一首歌可能被「预取」和「正在播」同时请求，single-flight 保证只打一次网络。
 */
@Singleton
class UrlResolver @Inject constructor(
    private val provider: PlayUrlProvider,
) {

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
        val hit = cache[key] ?: return null
        if (isExpired(hit, System.currentTimeMillis())) {
            cache.remove(key)
            headersByUrl.remove(hit.url)
            return null
        }
        return hit
    }

    /** 解析（命中缓存直接返回）。同一 key 并发只打一次网络。 */
    suspend fun resolve(
        song: Song,
        quality: AudioQuality,
        force: Boolean = false,
    ): CachedUrl {
        // 键带平台：网易云与 QQ 同数字 id 不能命中对方的直链
        val key = keyOf("${song.source.name}|${song.id}", quality)
        if (!force) peek(key)?.let { return it }
        val startedAt = System.currentTimeMillis()
        val genAtStart = clearGeneration
        val keyGenAtStart = keyGenerations[key] ?: 0L

        val entry = synchronized(locks) {
            locks.getOrPut(key) { LockEntry() }.also { it.refs++ }
        }
        try {
            return entry.mutex.withLock {
                val hit = peek(key)
                if (hit != null && (!force || hit.cachedAtMs >= startedAt)) {
                    // 非 force 命中直接用；force 时若等待期间别人刚刷新过，也不用再打一次
                    return@withLock hit
                }
                val resolved: ResolvedSource = provider.resolve(song, quality)
                val cached = CachedUrl(
                    url = resolved.url,
                    headers = resolved.headers,
                    expiresAtMs = resolved.expiresAtMs,
                    encrypted = resolved.encrypted,
                    fallbackUrl = resolved.fallbackUrl,
                    actualQuality = resolved.actualQuality,
                )
                // 解析期间被 invalidate/clearAll：结果可以给调用方用，但不能写回缓存复活
                if (genAtStart == clearGeneration &&
                    keyGenAtStart == (keyGenerations[key] ?: 0L)
                ) {
                    put(key, cached)
                }
                cached
            }
        } finally {
            synchronized(locks) {
                entry.refs--
                if (entry.refs <= 0) locks.remove(key, entry)
            }
        }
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
                    resolve(song, quality)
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
        // 兜底上限从入缓存时刻算：服务端给多久都最多信 SAFE_TTL
        val deadline = minOf(entry.expiresAtMs ?: Long.MAX_VALUE, entry.cachedAtMs + SAFE_TTL_MS)
        return nowMs >= deadline
    }

    companion object {
        const val CAPACITY = 64

        /**
         * 兜底 TTL：即使服务端说 30 分钟，也只信 5 分钟。
         * 依据是协议文档「直链寿命几十分钟且与请求者相关，禁止缓存超过 5 分钟」。
         */
        const val SAFE_TTL_MS = 5 * 60 * 1000L

        const val PREFETCH_MAX = 4

        /** [songKey] 应带平台，如 "NETEASE|123" */
        fun keyOf(songKey: String, quality: AudioQuality): String = "$songKey|${quality.name}"
    }
}
