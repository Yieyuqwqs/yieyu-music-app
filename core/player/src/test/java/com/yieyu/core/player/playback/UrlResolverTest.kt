package com.yieyu.core.player.playback

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.player.OfflineAudioCache
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UrlResolverTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = id, artist = "a", source = source)

    @Test
    fun expiry_capsAtSafeTtlFromCachedAt() {
        val resolver = UrlResolver(PlayUrlProvider { _, _ -> ResolvedSource("https://x/a.mp3") })
        val cachedAt = 1_000_000L
        // 服务端说 1 小时后过期，也只信 5 分钟
        val entry = CachedUrl(
            url = "https://x/a.mp3",
            headers = emptyMap(),
            expiresAtMs = cachedAt + 60 * 60 * 1000L,
            cachedAtMs = cachedAt,
        )
        assertFalse(resolver.isExpired(entry, cachedAt + UrlResolver.SAFE_TTL_MS - 1))
        assertTrue(resolver.isExpired(entry, cachedAt + UrlResolver.SAFE_TTL_MS))
        // 没给过期时间同样按兜底 TTL 过期（旧实现永不过期）
        val noExpiry = entry.copy(expiresAtMs = null)
        assertTrue(resolver.isExpired(noExpiry, cachedAt + UrlResolver.SAFE_TTL_MS + 1))
    }

    @Test
    fun cacheKey_includesPlatform() = runBlocking {
        var calls = 0
        val resolver = UrlResolver(
            PlayUrlProvider { song, _ ->
                calls++
                ResolvedSource("https://x/${song.source.name}-${song.id}.mp3")
            },
        )
        val netease = resolver.resolve(song("123"), AudioQuality.HIGH)
        val qq = resolver.resolve(song("123", MusicPlatform.QQ), AudioQuality.HIGH)
        assertEquals(2, calls)
        assertTrue(netease.url.contains("NETEASE"))
        assertTrue(qq.url.contains("QQ"))
        // 同平台同 id 命中缓存，不再打网络
        resolver.resolve(song("123"), AudioQuality.HIGH)
        assertEquals(2, calls)
    }

    @Test
    fun invalidate_removesEntryAndHeaders() = runBlocking {
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                ResolvedSource(
                    url = "https://x/a.mp3",
                    headers = mapOf("Referer" to "https://ref/"),
                    fallbackUrl = "http://x/a.mp3",
                    actualQuality = AudioQuality.STANDARD,
                )
            },
        )
        val cached = resolver.resolve(song("1"), AudioQuality.HIGH)
        assertEquals("http://x/a.mp3", cached.fallbackUrl)
        assertEquals(AudioQuality.STANDARD, cached.actualQuality)
        assertEquals(mapOf("Referer" to "https://ref/"), resolver.headersFor("https://x/a.mp3"))
        resolver.invalidate("NETEASE|1", AudioQuality.HIGH)
        assertNull(resolver.peek(UrlResolver.keyOf("NETEASE|1", AudioQuality.HIGH)))
        assertTrue(resolver.headersFor("https://x/a.mp3").isEmpty())
    }

    /** 搜索替身：每个平台都回一首同名同歌手同时长的候选 */
    private fun searchStub(): MusicRepository = object : MusicRepository {
        override suspend fun search(
            keyword: String,
            page: Int,
            pageSize: Int,
            platform: MusicPlatform?,
        ): List<Song> = listOf(
            Song(
                id = "cand-${platform?.name}",
                title = "晴天",
                artist = "周杰伦",
                durationMs = 269_000L,
                source = platform ?: MusicPlatform.NETEASE,
            ),
        )

        override suspend fun getPlayUrl(
            songId: String,
            quality: AudioQuality,
            source: MusicPlatform,
        ): PlayUrl = throw IllegalStateException("stub")

        override suspend fun getLyric(song: Song): Lyric = Lyric.EMPTY
    }

    @Test
    fun resolve_originFails_autoCrossSourceWithLabel() = runBlocking {
        val target = Song(
            id = "mid1", title = "晴天", artist = "周杰伦",
            durationMs = 269_000L, source = MusicPlatform.QQ,
        )
        val resolver = UrlResolver(
            PlayUrlProvider { song, _ ->
                if (song.source == MusicPlatform.QQ) {
                    throw IllegalStateException("QQ 试听拦截")
                }
                ResolvedSource("https://x/${song.source.name}.mp3")
            },
            searchStub(),
        )
        val cached = resolver.resolve(target, AudioQuality.HIGH)
        // 换到了其他平台且如实标注，不冒充 QQ
        assertTrue(cached.actualSource != MusicPlatform.QQ)
        assertTrue(cached.sourceSwitchNote!!.contains("已换源"))
        assertTrue(cached.url.contains(cached.actualSource!!.name))
        // 结果缓存在原曲键下：再 resolve 直接命中，不重复搜索/解析
        val again = resolver.resolve(target, AudioQuality.HIGH)
        assertEquals(cached.url, again.url)
        assertEquals(cached.actualSource, again.actualSource)
    }

    @Test
    fun resolve_noCandidate_throwsOriginalWithSummary() = runBlocking {
        val target = Song(
            id = "mid1", title = "不存在的歌", artist = "某人",
            durationMs = 100_000L, source = MusicPlatform.QQ,
        )
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ -> throw IllegalStateException("QQ 试听拦截") },
            searchStub(),
        )
        try {
            resolver.resolve(target, AudioQuality.HIGH)
            fail("应抛错")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("QQ 试听拦截"))
            assertTrue(e.message!!.contains("未匹配到"))
        }
    }

    @Test
    fun resolve_prefetchDoesNotCrossSource() = runBlocking {
        var searches = 0
        val counting = object : MusicRepository {
            override suspend fun search(
                keyword: String,
                page: Int,
                pageSize: Int,
                platform: MusicPlatform?,
            ): List<Song> {
                searches++
                return emptyList()
            }

            override suspend fun getPlayUrl(
                songId: String,
                quality: AudioQuality,
                source: MusicPlatform,
            ): PlayUrl = throw IllegalStateException("stub")

            override suspend fun getLyric(song: Song): Lyric = Lyric.EMPTY
        }
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ -> throw IllegalStateException("解析失败") },
            counting,
        )
        try {
            resolver.resolve(
                Song(
                    id = "1", title = "晴天", artist = "周杰伦",
                    durationMs = 269_000L, source = MusicPlatform.QQ,
                ),
                AudioQuality.HIGH,
                allowCrossSource = false,
            )
            fail("应抛错")
        } catch (_: IllegalStateException) {
            // 预期
        }
        assertEquals(0, searches)
    }

    // ---------------------------------------------------------- 智能离线缓存

    private fun offlineCacheWith(song: Song, quality: AudioQuality): OfflineAudioCache {
        val dir = java.nio.file.Files.createTempDirectory("url-resolver-cache").toFile()
        val cache = OfflineAudioCache.forDirectory(dir)
        val part = cache.partFileFor(song)
        part.parentFile?.mkdirs()
        part.writeBytes(ByteArray(2048) { 1 })
        cache.commit(song, quality, nowMs = 1000L)
        return cache
    }

    private val emptyRepository = object : MusicRepository {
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
        ): PlayUrl = throw IllegalStateException("stub")

        override suspend fun getLyric(song: Song): Lyric = Lyric.EMPTY
    }

    @Test
    fun offlineCache_preferredWhenQualitySufficient() = runBlocking {
        var networkCalls = 0
        val cachedSong = song("42")
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                networkCalls++
                ResolvedSource("https://x/42.mp3")
            },
            emptyRepository,
            offlineCacheWith(cachedSong, AudioQuality.HIGH),
        )
        val resolved = resolver.resolve(cachedSong, AudioQuality.HIGH)
        assertEquals(0, networkCalls)
        assertTrue(resolved.url.startsWith("file:"))
        assertEquals(AudioQuality.HIGH, resolved.actualQuality)
        assertTrue(resolved.sourceSwitchNote!!.contains("智能离线缓存"))
        // peek（DataSource 路径）同样命中本地文件
        val peeked = resolver.peek(UrlResolver.keyOf("NETEASE|42", AudioQuality.HIGH))
        assertTrue(peeked!!.url.startsWith("file:"))
        // 本地文件不按直链 TTL 过期
        assertFalse(
            resolver.isExpired(
                peeked,
                peeked.cachedAtMs + UrlResolver.SAFE_TTL_MS + 1,
            ),
        )
    }

    @Test
    fun resolve_totalTimeout_failsWithVisibleReason() = runBlocking {
        // 通道卡死（慢网关/自定义源死等）必须在总预算内失败并给出
        // 用户可见原因，绝不无限缓冲（2026-12-12 真机反馈）
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                delay(60_000)
                ResolvedSource("https://x/never.mp3")
            },
        )
        resolver.resolveTimeoutMs = 300
        val startedAt = System.currentTimeMillis()
        try {
            resolver.resolve(song("slow"), AudioQuality.HIGH, allowCrossSource = false)
            fail("应超时失败")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("解析超时"))
        }
        assertTrue(System.currentTimeMillis() - startedAt < 10_000)
    }

    @Test
    fun offlineCache_lowerQualityOnlyAsFallback() = runBlocking {
        val cachedSong = song("43")
        // 联网能取到 FLAC：不被 320k 缓存悄悄降档
        val online = UrlResolver(
            PlayUrlProvider { _, _ -> ResolvedSource("https://x/43.flac") },
            emptyRepository,
            offlineCacheWith(cachedSong, AudioQuality.HIGH),
        )
        // resolve 前 peek 不给低档缓存（DataSource 拿不到会走 warmUp→resolve 联网取高档）
        assertNull(online.peek(UrlResolver.keyOf("NETEASE|43", AudioQuality.FLAC)))
        val resolved = online.resolve(cachedSong, AudioQuality.FLAC)
        assertEquals("https://x/43.flac", resolved.url)
        // resolve 后 peek 必须给刚解析的 FLAC 直链：warmUp 后重新 prepare，
        // DataSource 正是靠 peek 拿到它，不能又回退到低档离线文件
        assertEquals(
            "https://x/43.flac",
            online.peek(UrlResolver.keyOf("NETEASE|43", AudioQuality.FLAC))!!.url,
        )

        // 联网失败（断网）：低档缓存兜底，实际音质如实标注
        val offline = UrlResolver(
            PlayUrlProvider { _, _ -> throw IllegalStateException("无网络") },
            emptyRepository,
            offlineCacheWith(cachedSong, AudioQuality.HIGH),
        )
        val fallback = offline.resolve(
            cachedSong,
            AudioQuality.FLAC,
            allowCrossSource = false,
        )
        assertTrue(fallback.url.startsWith("file:"))
        assertEquals(AudioQuality.HIGH, fallback.actualQuality)
    }
}
