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

    private val locks = ConcurrentHashMap<String, Mutex>()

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
        if (isExpired(hit)) {
            cache.remove(key)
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
        val key = keyOf(song.id, quality)
        if (!force) peek(key)?.let { return it }

        val lock = locks.getOrPut(key) { Mutex() }
        return lock.withLock {
            if (!force) peek(key)?.let { return@withLock it }
            val resolved: ResolvedSource = provider.resolve(song, quality)
            val entry = CachedUrl(
                url = resolved.url,
                headers = resolved.headers,
                expiresAtMs = resolved.expiresAtMs,
                encrypted = resolved.encrypted,
            )
            put(key, entry)
            entry
        }
    }

    fun invalidate(songId: String, quality: AudioQuality) {
        put(keyOf(songId, quality), null)
    }

    /** 清空全部直链缓存（设置页「清空播放链接缓存」用；直链本来就不该长期存着） */
    @Synchronized
    fun clearAll() {
        cache.clear()
        headersByUrl.clear()
        locks.clear()
    }

    /** 当前缓存条数（设置页显示用） */
    @Synchronized
    fun size(): Int = cache.size

    /** 预取下一批（失败静默：预取只是优化，不该影响播放） */
    fun prefetch(scope: CoroutineScope, songs: List<Song>, quality: AudioQuality) {
        for (song in songs) {
            scope.launch { runCatching { resolve(song, quality) } }
        }
    }

    @Synchronized
    fun put(key: String, value: CachedUrl?) {
        if (value == null) {
            cache.remove(key)
        } else {
            cache[key] = value
            if (value.headers.isNotEmpty()) headersByUrl[value.url] = value.headers
        }
    }

    private fun isExpired(entry: CachedUrl): Boolean {
        val now = System.currentTimeMillis()
        val deadline = entry.expiresAtMs?.let { minOf(it, now + SAFE_TTL_MS) } ?: (now + SAFE_TTL_MS)
        return now >= deadline
    }

    companion object {
        const val CAPACITY = 64

        /**
         * 兜底 TTL：即使服务端说 30 分钟，也只信 5 分钟。
         * 依据是协议文档「直链寿命几十分钟且与请求者相关，禁止缓存超过 5 分钟」。
         */
        const val SAFE_TTL_MS = 5 * 60 * 1000L

        fun keyOf(songId: String, quality: AudioQuality): String = "$songId|${quality.name}"
    }
}
