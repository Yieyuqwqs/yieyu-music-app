package com.yieyu.core.player.playback

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
}
