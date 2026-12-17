package com.yieyu.core.player.playback

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS
import com.yieyu.core.domain.repository.FailurePolicy
import com.yieyu.core.domain.repository.FailureStep
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.ResolveAttempt
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.player.OfflineAudioCache
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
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
    fun resolve_originFails_explicitCrossSourceWithLabel() = runBlocking {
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
        // 候选序列：原平台失败自动走到跨平台尾部
        val cached = resolver.resolve(target, AudioQuality.HIGH, )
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
            resolver.resolve(target, AudioQuality.HIGH, )
            fail("应抛错")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("QQ 试听拦截"))
            assertTrue(e.message!!.contains("未匹配到"))
        }
    }

    @Test
    fun resolve_crossFindTransientSearchFailure_notNegativeCached() = runBlocking {
        // 第一轮各平台搜索全瞬时失败（断连），第二轮恢复：
        // 失败结果若进 10 分钟负缓存，第二次换源会直接放弃。
        var searchRounds = 0
        val flaky = object : MusicRepository {
            override suspend fun search(
                keyword: String,
                page: Int,
                pageSize: Int,
                platform: MusicPlatform?,
            ): List<Song> {
                if (searchRounds == 0) throw IllegalStateException("connection reset")
                return listOf(
                    Song(
                        id = "cand-${platform?.name}",
                        title = "晴天",
                        artist = "周杰伦",
                        durationMs = 269_000L,
                        source = platform ?: MusicPlatform.NETEASE,
                    ),
                )
            }

            override suspend fun getPlayUrl(
                songId: String,
                quality: AudioQuality,
                source: MusicPlatform,
            ): PlayUrl = throw IllegalStateException("stub")

            override suspend fun getLyric(song: Song): Lyric = Lyric.EMPTY
        }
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
            flaky,
        )
        try {
            resolver.resolve(target, AudioQuality.HIGH, )
            fail("第一轮搜索全失败应抛错")
        } catch (_: IllegalStateException) {
            // 预期
        }
        searchRounds = 1
        val cached = resolver.resolve(
            target, AudioQuality.HIGH, force = true,
        )
        assertTrue(cached.actualSource != MusicPlatform.QQ)
        assertTrue(cached.sourceSwitchNote!!.contains("已换源"))
    }

    @Test
    fun resolve_prefetchScopeDoesNotCrossSource() = runBlocking {
        // 预取口径：只走基础尝试，失败直接抛原错误，不搜其他平台
        var searches = 0
        val counting = object : MusicRepository {
            override suspend fun search(
                keyword: String,
                page: Int,
                pageSize: Int,
                platform: MusicPlatform?,
            ): List<Song> {
                searches++
                return searchStub().search(keyword, page, pageSize, platform)
            }

            override suspend fun getPlayUrl(
                songId: String,
                quality: AudioQuality,
                source: MusicPlatform,
            ): PlayUrl = throw IllegalStateException("stub")

            override suspend fun getLyric(song: Song): Lyric = Lyric.EMPTY
        }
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
            counting,
        )
        try {
            resolver.resolve(
                target, AudioQuality.HIGH, scope = CandidateScope.PREFETCH,
            )
            fail("应抛原平台错误")
        } catch (e: IllegalStateException) {
            assertEquals("QQ 试听拦截", e.message)
        }
        assertEquals(0, searches)
        // 全序列默认走尾部：同一首原平台失败自动跨平台出声
        val sequenced = resolver.resolve(target, AudioQuality.HIGH)
        assertTrue(sequenced.actualSource != MusicPlatform.QQ)
        assertTrue(searches > 0)

        // 手动换源入口保留：不先试原平台，直接匹配候选
        val crossed = resolver.resolveViaCrossSource(target, AudioQuality.HIGH)
        assertTrue(crossed != null)
        assertTrue(crossed!!.actualSource != MusicPlatform.QQ)
        assertTrue(crossed.sourceSwitchNote!!.contains("已换源"))
        assertTrue(searches > 0)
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
                scope = CandidateScope.PREFETCH,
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
    fun offlineCache_notPreferredOverOnline_peekDoesNotSubstitute() = runBlocking {
        // 旧版口径：离线缓存音质达标也不优先于联网直链；
        // peek 不返回离线文件顶替（否则播放器绕过联网直接播本地）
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
        assertNull(resolver.peek(UrlResolver.keyOf("NETEASE|42", AudioQuality.HIGH)))
        val resolved = resolver.resolve(cachedSong, AudioQuality.HIGH)
        assertEquals(1, networkCalls)
        assertEquals("https://x/42.mp3", resolved.url)

        // 联网失败才用离线文件兜底，且不写进直链缓存：
        // peek 仍为 null，下次播放仍先联网
        val offline = UrlResolver(
            PlayUrlProvider { _, _ -> throw IllegalStateException("无网络") },
            emptyRepository,
            offlineCacheWith(cachedSong, AudioQuality.HIGH),
        )
        val fallback = offline.resolve(cachedSong, AudioQuality.HIGH)
        assertTrue(fallback.url.startsWith("file:"))
        assertEquals(AudioQuality.HIGH, fallback.actualQuality)
        assertTrue(fallback.sourceSwitchNote!!.contains("智能离线缓存"))
        assertNull(offline.peek(UrlResolver.keyOf("NETEASE|42", AudioQuality.HIGH)))
        // 本地文件条目本身不按直链 TTL 过期
        assertFalse(
            offline.isExpired(
                fallback,
                fallback.cachedAtMs + UrlResolver.SAFE_TTL_MS + 1,
            ),
        )
    }

    @Test
    fun resolve_noTotalTimeoutByDefault_waitsForSlowProvider() = runBlocking {
        // 旧版口径：默认不套解析总超时封顶，慢但能回的通道等它回来，
        // 不掐成「解析超时」（显式传 timeoutMs 才封顶，见下方用例）
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                delay(400)
                ResolvedSource("https://x/slow.mp3")
            },
        )
        val resolved = resolver.resolve(song("slow"), AudioQuality.HIGH)
        assertEquals("https://x/slow.mp3", resolved.url)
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
        // resolve 前 peek 不给离线缓存顶替（DataSource 拿不到会走 warmUp→resolve 联网取高档）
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
            scope = CandidateScope.PREFETCH,
        )
        assertTrue(fallback.url.startsWith("file:"))
        assertEquals(AudioQuality.HIGH, fallback.actualQuality)
        // 兜底不进直链缓存，下次仍先联网
        assertNull(offline.peek(UrlResolver.keyOf("NETEASE|43", AudioQuality.FLAC)))
    }

    // ---------------------------------------------------------- 通道竞速

    private fun lane(
        label: String,
        priority: Int,
        task: suspend () -> ResolvedSource?,
    ) = ResolveRace.Lane(label, priority, task = task)

    private suspend fun awaitTrue(timeoutMs: Long = 2_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) delay(10)
        assertTrue(condition())
    }

    @Test
    fun race_perfectFirstSuccess_noGraceWait_loserCancelled() = runBlocking {
        val loserCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val startedAt = System.currentTimeMillis()
        val winner = ResolveRace.race(
            lanes = listOf(
                lane("平台直连", 0) {
                    delay(30)
                    ResolvedSource("https://x/direct.mp3", actualQuality = AudioQuality.HIGH)
                },
                lane("解析网关", 1) {
                    try {
                        delay(10_000)
                        ResolvedSource("https://x/gateway.mp3", actualQuality = AudioQuality.HIGH)
                    } finally {
                        loserCancelled.set(true)
                    }
                },
            ),
            requestedQuality = AudioQuality.HIGH,
            // 宽限故意给足：完美结果（达音质+最高优先级）必须零等待胜出
            graceMs = 5_000,
            qualityOf = { it.actualQuality },
        )
        assertEquals("https://x/direct.mp3", winner.url)
        assertTrue(System.currentTimeMillis() - startedAt < 2_000)
        awaitTrue { loserCancelled.get() }
    }

    @Test
    fun race_graceWindow_higherQualityLaterArrivalWins() = runBlocking {
        // 低优先级通道先到但降了档：宽限内高优先级通道带着请求音质到达，必须翻盘
        val winner = ResolveRace.race(
            lanes = listOf(
                lane("平台直连", 0) {
                    delay(120)
                    ResolvedSource("https://x/direct.flac", actualQuality = AudioQuality.FLAC)
                },
                lane("自定义音源", 1) {
                    delay(10)
                    ResolvedSource("https://x/custom.mp3", actualQuality = AudioQuality.STANDARD)
                },
            ),
            requestedQuality = AudioQuality.FLAC,
            graceMs = 500,
            qualityOf = { it.actualQuality },
        )
        assertEquals("https://x/direct.flac", winner.url)
    }

    @Test
    fun race_graceWindow_sameQualityHigherPriorityWins() = runBlocking {
        // 同音质时用户排前面的通道胜（登录态直连不被先到的网关抢走）
        val winner = ResolveRace.race(
            lanes = listOf(
                lane("平台直连", 0) {
                    delay(120)
                    ResolvedSource("https://x/direct.mp3", actualQuality = AudioQuality.HIGH)
                },
                lane("解析网关", 1) {
                    delay(10)
                    ResolvedSource("https://x/gateway.mp3", actualQuality = AudioQuality.HIGH)
                },
            ),
            requestedQuality = AudioQuality.HIGH,
            graceMs = 500,
            qualityOf = { it.actualQuality },
        )
        assertEquals("https://x/direct.mp3", winner.url)
    }

    @Test
    fun race_graceExpires_usesArrivedResultAndCancelsPending() = runBlocking {
        val pendingCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val startedAt = System.currentTimeMillis()
        val winner = ResolveRace.race(
            lanes = listOf(
                lane("平台直连", 0) {
                    try {
                        delay(10_000)
                        ResolvedSource("https://x/direct.flac", actualQuality = AudioQuality.FLAC)
                    } finally {
                        pendingCancelled.set(true)
                    }
                },
                lane("解析网关", 1) {
                    delay(10)
                    ResolvedSource("https://x/gateway.mp3", actualQuality = AudioQuality.STANDARD)
                },
            ),
            requestedQuality = AudioQuality.FLAC,
            graceMs = 150,
            qualityOf = { it.actualQuality },
        )
        // 宽限一过就用已到的降档结果，绝不为「可能更好」等满慢通道
        assertEquals("https://x/gateway.mp3", winner.url)
        assertTrue(System.currentTimeMillis() - startedAt < 2_000)
        awaitTrue { pendingCancelled.get() }
    }

    @Test
    fun race_encryptedFirstArrival_plainLaterArrivalWins() = runBlocking {
        // 加密链先到且音质达标也不能「完美胜出」取消明文通道：
        // 明文链在宽限内到达必须翻盘；全场只有加密链时才拿它兜底
        val winner = ResolveRace.race(
            lanes = listOf(
                lane("解析网关", 0) {
                    delay(10)
                    ResolvedSource(
                        "https://x/encrypted.flac",
                        actualQuality = AudioQuality.FLAC,
                        encrypted = true,
                    )
                },
                lane("自定义音源", 1) {
                    delay(120)
                    ResolvedSource("https://x/plain.mp3", actualQuality = AudioQuality.STANDARD)
                },
            ),
            requestedQuality = AudioQuality.FLAC,
            graceMs = 500,
            qualityOf = { it.actualQuality },
            encryptedOf = { it.encrypted },
        )
        assertEquals("https://x/plain.mp3", winner.url)
    }

    @Test
    fun race_failureAndEmptyLanesDoNotBlock() = runBlocking {
        val winner = ResolveRace.race(
            lanes = listOf(
                lane("平台直连", 0) { throw IllegalStateException("试听拦截") },
                lane("自定义音源", 1) { null },
                lane("解析网关", 2) {
                    delay(50)
                    ResolvedSource("https://x/gateway.mp3", actualQuality = AudioQuality.HIGH)
                },
            ),
            requestedQuality = AudioQuality.HIGH,
            qualityOf = { it.actualQuality },
        )
        assertEquals("https://x/gateway.mp3", winner.url)
    }

    @Test
    fun race_allFail_detailsInPriorityOrder() = runBlocking {
        try {
            ResolveRace.race(
                lanes = listOf(
                    // 到达顺序与优先级序故意相反：明细必须按优先级排，不按谁先挂
                    lane("自定义音源", 2) {
                        withTimeout(50) {
                            delay(10_000)
                            ResolvedSource("https://x/never.mp3")
                        }
                    },
                    lane("平台直连", 0) {
                        delay(80)
                        throw IllegalStateException("地区受限")
                    },
                    lane("解析网关", 1) { null },
                ),
                requestedQuality = AudioQuality.HIGH,
                qualityOf = { it.actualQuality },
            )
            fail("应全部失败")
        } catch (e: ResolveRace.AllFailed) {
            assertEquals(
                listOf(
                    "平台直连：地区受限",
                    "解析网关：暂无可用解析",
                    "自定义音源：超时未返回",
                ),
                e.failures,
            )
            assertTrue(e.message!!.contains("解析失败（平台直连：地区受限；"))
        }
    }
    @Test
    fun race_laneThrowsError_otherLaneStillWins() = runBlocking {
        // 单 lane 抛 Error（脚本引擎 LinkageError 类）不能挂死竞速
        val winner = ResolveRace.race(
            lanes = listOf(
                lane("自定义音源", 0) { throw AssertionError("脚本引擎炸了") },
                lane("平台直连", 1) {
                    delay(30)
                    ResolvedSource("https://x/direct.mp3", actualQuality = AudioQuality.HIGH)
                },
            ),
            requestedQuality = AudioQuality.HIGH,
            qualityOf = { it.actualQuality },
        )
        assertEquals("https://x/direct.mp3", winner.url)
    }

    @Test
    fun race_allFailWithError_detailsRecorded() = runBlocking {
        try {
            ResolveRace.race(
                lanes = listOf(
                    lane("自定义音源", 0) { throw LinkageError("native 库缺失") },
                    lane("平台直连", 1) { throw IllegalStateException("地区受限") },
                ),
                requestedQuality = AudioQuality.HIGH,
                qualityOf = { it.actualQuality },
            )
            fail("应全部失败")
        } catch (e: ResolveRace.AllFailed) {
            assertEquals(
                listOf("自定义音源：native 库缺失", "平台直连：地区受限"),
                e.failures,
            )
        }
    }

    @Test
    fun race_downgradedFirstArrival_extendedGracePreservesQuality() = runBlocking {
        // 降档结果 10ms 先到、请求音质 500ms 才到：基础宽限 250ms
        // 会把降档结果定为胜者，降档延长宽限后请求音质必须翻盘
        val startedAt = System.currentTimeMillis()
        val winner = ResolveRace.race(
            lanes = listOf(
                lane("平台直连", 0) {
                    delay(500)
                    ResolvedSource("https://x/direct.flac", actualQuality = AudioQuality.FLAC)
                },
                lane("解析网关", 1) {
                    delay(10)
                    ResolvedSource("https://x/gateway.mp3", actualQuality = AudioQuality.STANDARD)
                },
            ),
            requestedQuality = AudioQuality.FLAC,
            qualityOf = { it.actualQuality },
        )
        assertEquals("https://x/direct.flac", winner.url)
        assertTrue(System.currentTimeMillis() - startedAt >= 450)
    }

    @Test
    fun graceMsFor_tiersAndCap() {
        val flac = AudioQuality.FLAC.ordinal
        // 达请求音质：基础宽限（保优先级），不延长
        assertEquals(250L, ResolveRace.graceMsFor(flac, flac, 250L))
        // 降一档/两档：每档多一个步长
        assertEquals(600L, ResolveRace.graceMsFor(flac - 1, flac, 250L))
        assertEquals(950L, ResolveRace.graceMsFor(flac - 2, flac, 250L))
        // 封顶 MAX_GRACE_MS；调用方显式大宽限不被反向砍小
        assertEquals(
            ResolveRace.MAX_GRACE_MS,
            ResolveRace.graceMsFor(0, AudioQuality.MASTER.ordinal, 250L),
        )
        assertEquals(5_000L, ResolveRace.graceMsFor(flac, flac, 5_000L))
    }

    @Test
    fun alignedBudgetMs_neverBelowCallTimeoutPlusSlack() {
        // 预算短于 callTimeout：抬到 callTimeout+余量，不先掐死通道
        assertEquals(10_500L, ResolveRace.alignedBudgetMs(8_000L, 10_000L))
        // 预算本就更长：原样
        assertEquals(12_000L, ResolveRace.alignedBudgetMs(12_000L, 10_000L))
        // 无底层单请求硬超时：原样
        assertEquals(8_000L, ResolveRace.alignedBudgetMs(8_000L, null))
        // 通道预算常数本身必须满足对齐不变量
        assertTrue(
            ResolveRace.DIRECT_LANE_BUDGET_MS >=
                ResolveRace.UNDERLYING_CALL_TIMEOUT_MS + ResolveRace.LANE_BUDGET_SLACK_MS,
        )
        // 网关旧口径不封顶（2026-12-13 夜雨拍板）：没有网关通道预算常数，等它一档一档试完；
        // 这里只钉直连/自定义两条自定义通道预算必须容得下脚本总预算（梯子多档不被通道掐死）
        assertTrue(
            ResolveRace.CUSTOM_LANE_BUDGET_MS >=
                CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS + ResolveRace.LANE_BUDGET_SLACK_MS,
        )
    }

    @Test
    fun race_laneBudgetAlignedToCallTimeout_notKilledEarly() = runBlocking {
        // 预算写 50ms 但底层 callTimeout 10 秒：对齐后 200ms 回来的
        // 结果不能被 50ms 预算掐死
        val winner = ResolveRace.race(
            lanes = listOf(
                ResolveRace.Lane(
                    label = "平台直连",
                    priority = 0,
                    budgetMs = 50L,
                    callTimeoutMs = 10_000L,
                ) {
                    delay(200)
                    ResolvedSource("https://x/direct.mp3", actualQuality = AudioQuality.HIGH)
                },
            ),
            requestedQuality = AudioQuality.HIGH,
            qualityOf = { it.actualQuality },
        )
        assertEquals("https://x/direct.mp3", winner.url)
    }

    @Test
    fun definitiveFailure_songLevelNoLinkOnly() {
        // 明确无链：快速失败，不跑降档梯子
        assertTrue(DefinitiveResolveFailure.isDefinitive("QQ 试听拦截"))
        assertTrue(DefinitiveResolveFailure.isDefinitive("汽水这首匿名只有 30 秒试听"))
        assertTrue(DefinitiveResolveFailure.isDefinitive("QQ 这首取不到直链（付费/VIP 曲目或无版权）"))
        assertTrue(DefinitiveResolveFailure.isDefinitive("哔哩视频不存在或已下架（pagelist 无分P）"))
        assertTrue(DefinitiveResolveFailure.isDefinitive("解析失败（解析网关：解析服务返回 code=404）"))
        assertTrue(DefinitiveResolveFailure.isDefinitive("地区受限"))
        // 不是明确无链：重试/降档真有机会，绝不快速失败
        assertFalse(DefinitiveResolveFailure.isDefinitive("解析超时（28 秒内未返回）"))
        assertFalse(DefinitiveResolveFailure.isDefinitive("连不上解析服务：timeout"))
        assertFalse(DefinitiveResolveFailure.isDefinitive("HTTP 403"))
        assertFalse(DefinitiveResolveFailure.isDefinitive("拿到的是加密直链（ekey）"))
        assertFalse(DefinitiveResolveFailure.isDefinitive("QQ 直连播放需先登录"))
        assertFalse(DefinitiveResolveFailure.isDefinitive(null))
        assertFalse(DefinitiveResolveFailure.isDefinitive(""))
        // 裸 404 数字串（可能是 id）不误判
        assertFalse(DefinitiveResolveFailure.isDefinitive("歌曲 123404567 解析失败"))
    }

    @Test
    fun resolve_providerThrowsError_stillCrossSources() = runBlocking {
        // provider 抛 Error 也不能跳过换源
        val target = Song(
            id = "mid1", title = "晴天", artist = "周杰伦",
            durationMs = 269_000L, source = MusicPlatform.QQ,
        )
        val resolver = UrlResolver(
            PlayUrlProvider { song, _ ->
                if (song.source == MusicPlatform.QQ) {
                    throw LinkageError("脚本引擎 native 库缺失")
                }
                ResolvedSource("https://x/${song.source.name}.mp3")
            },
            searchStub(),
        )
        val cached = resolver.resolve(target, AudioQuality.HIGH, )
        assertTrue(cached.actualSource != MusicPlatform.QQ)
        assertTrue(cached.sourceSwitchNote!!.contains("已换源"))
    }

    @Test
    fun resolve_backupUrlRegisteredForDataSourceSwitch() = runBlocking {
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                ResolvedSource(
                    url = "https://cdn-a/x.m4a",
                    headers = mapOf("Referer" to "https://www.bilibili.com/"),
                    backupUrl = "https://cdn-b/x.m4a",
                    actualQuality = AudioQuality.HIGH,
                )
            },
        )
        val cached = resolver.resolve(song("bv1", MusicPlatform.BILIBILI), AudioQuality.HIGH)
        assertEquals("https://cdn-b/x.m4a", cached.backupUrl)
        // DataSource 按主链查备用链；备用链请求头与主链同口径
        assertEquals("https://cdn-b/x.m4a", resolver.backupUrlFor("https://cdn-a/x.m4a"))
        assertEquals(
            mapOf("Referer" to "https://www.bilibili.com/"),
            resolver.headersFor("https://cdn-b/x.m4a"),
        )
        // 失效后备用登记一并清，不留过期备用链
        resolver.invalidate("BILIBILI|bv1", AudioQuality.HIGH)
        assertNull(resolver.backupUrlFor("https://cdn-a/x.m4a"))
    }

    @Test
    fun resolve_sequenceOrderOriginFirstTailOnce() = runBlocking {
        // 序列逐个试：原平台先试、失败才进尾部；尾部全失败后同一首再解析不重复走尾部（防降档梯子放大网关请求），
        // 手动重试解除后才再走。
        val tried = mutableListOf<MusicPlatform>()
        val target = Song(
            id = "mid9", title = "晴天", artist = "周杰伦",
            durationMs = 269_000L, source = MusicPlatform.QQ,
        )
        val resolver = UrlResolver(
            PlayUrlProvider { song, _ ->
                tried += song.source
                throw IllegalStateException("${song.source.name} 无链")
            },
            searchStub(),
        )
        try {
            resolver.resolve(target, AudioQuality.HIGH)
            fail("全序列失败应抛错")
        } catch (_: IllegalStateException) {
            // 预期：全失败不假播，错误如实上抛
        }
        assertEquals(MusicPlatform.QQ, tried.first())
        assertTrue(tried.size > 1)
        assertTrue(tried.size <= 1 + UrlResolver.MAX_AUTO_CROSS_TRIES)
        val firstRound = tried.size
        try {
            resolver.resolve(target, AudioQuality.STANDARD, force = true)
            fail("尾部只走一遍，仍应抛错")
        } catch (_: IllegalStateException) {
            // 预期
        }
        // 第二轮只试原平台一档，尾部不重走
        assertEquals(firstRound + 1, tried.size)
        resolver.resetCrossTail("QQ|mid9")
        try {
            resolver.resolve(target, AudioQuality.STANDARD, force = true)
            fail("解除后尾部再走，仍全失败应抛错")
        } catch (_: IllegalStateException) {
            // 预期
        }
        assertTrue(tried.size > firstRound + 1)
    }

    @Test
    fun resolve_perCallTimeoutBudgetEnforced() = runBlocking {
        // 显式传 timeoutMs 才封顶（默认不套，见上方慢通道用例）
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                delay(60_000)
                ResolvedSource("https://x/never.mp3")
            },
        )
        val startedAt = System.currentTimeMillis()
        try {
            resolver.resolve(
                song("slow2"), AudioQuality.HIGH,
                scope = CandidateScope.PREFETCH, timeoutMs = 200L,
            )
            fail("应超时失败")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("解析超时"))
        }
        assertTrue(System.currentTimeMillis() - startedAt < 10_000)
    }

    @Test
    fun resolve_switchServiceOff_noCrossTail() = runBlocking {
        // 失败三步「换服务」关：原平台失败直接报错，不走跨平台尾部
        val tried = mutableListOf<MusicPlatform>()
        val target = Song(
            id = "mid10", title = "晴天", artist = "周杰伦",
            durationMs = 269_000L, source = MusicPlatform.QQ,
        )
        val provider = object : PlayUrlProvider {
            override suspend fun resolve(song: Song, quality: AudioQuality): ResolvedSource {
                tried += song.source
                throw IllegalStateException("无链")
            }

            override fun failurePolicy(): FailurePolicy =
                FailurePolicy(disabled = setOf(FailureStep.SWITCH_SERVICE))
        }
        val resolver = UrlResolver(provider, searchStub())
        try {
            resolver.resolve(target, AudioQuality.HIGH)
            fail("换服务关时原平台失败应直接抛错")
        } catch (_: IllegalStateException) {
            // 预期：停在当前歌报错，不假播、不换源
        }
        assertEquals(listOf(MusicPlatform.QQ), tried)
    }

    @Test
    fun resolve_rateLimited_noCrossTail() = runBlocking {
        // 原计划撞限流停手后不进跨平台尾部：尾部照打网关只会把限流打狠
        var searches = 0
        val counting = object : MusicRepository {
            override suspend fun search(
                keyword: String,
                page: Int,
                pageSize: Int,
                platform: MusicPlatform?,
            ): List<Song> {
                searches++
                return searchStub().search(keyword, page, pageSize, platform)
            }

            override suspend fun getPlayUrl(
                songId: String,
                quality: AudioQuality,
                source: MusicPlatform,
            ): PlayUrl = throw IllegalStateException("stub")

            override suspend fun getLyric(song: Song): Lyric = Lyric.EMPTY
        }
        val target = Song(
            id = "mid11", title = "晴天", artist = "周杰伦",
            durationMs = 269_000L, source = MusicPlatform.QQ,
        )
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                throw IllegalStateException("解析网关请求过于频繁，稍后再试")
            },
            counting,
        )
        try {
            resolver.resolve(target, AudioQuality.HIGH)
            fail("限流应如实抛错")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("过于频繁"))
        }
        assertEquals(0, searches)
    }

    @Test
    fun resolve_crossCandidateAttemptNotStoredUnderOriginKey() = runBlocking {
        // 候选 attempt 身份只属于候选自己的键；原曲键条目 attempt 置空，
        // 流失败不会拿候选身份去砍原计划
        val attempt = ResolveAttempt(ResolveChannel.GATEWAY, AudioQuality.HIGH)
        val target = Song(
            id = "mid12", title = "晴天", artist = "周杰伦",
            durationMs = 269_000L, source = MusicPlatform.QQ,
        )
        val provider = object : PlayUrlProvider {
            override suspend fun resolve(song: Song, quality: AudioQuality): ResolvedSource =
                resolvePlan(song, quality, null)

            override suspend fun resolvePlan(
                song: Song,
                quality: AudioQuality,
                resumeAfter: ResolveAttempt?,
            ): ResolvedSource {
                if (song.source == MusicPlatform.QQ) {
                    throw IllegalStateException("QQ 试听拦截")
                }
                return ResolvedSource(
                    url = "https://x/${song.source.name}.mp3",
                    attempt = attempt,
                )
            }
        }
        val resolver = UrlResolver(provider, searchStub())
        val cached = resolver.resolve(target, AudioQuality.HIGH)
        assertTrue(cached.actualSource != MusicPlatform.QQ)
        assertNull(cached.attempt)
        val originEntry = resolver.peek(
            UrlResolver.keyOf("QQ|mid12", AudioQuality.HIGH),
        )
        assertNull(originEntry?.attempt)
        // 候选自己的键保留 attempt 身份
        val candidateEntry = resolver.peek(
            UrlResolver.keyOf(
                "${cached.actualSource!!.name}|cand-${cached.actualSource!!.name}",
                AudioQuality.HIGH,
            ),
        )
        assertEquals(attempt, candidateEntry?.attempt)
    }

    @Test
    fun prefetch_basicAttemptOnly() = runBlocking {
        // 预取只走基础尝试：不走满计划、不进跨平台尾部
        var basicCalls = 0
        var planCalls = 0
        val provider = object : PlayUrlProvider {
            override suspend fun resolve(song: Song, quality: AudioQuality): ResolvedSource =
                resolvePlan(song, quality, null)

            override suspend fun resolvePlan(
                song: Song,
                quality: AudioQuality,
                resumeAfter: ResolveAttempt?,
            ): ResolvedSource {
                planCalls++
                return ResolvedSource("https://x/plan.mp3")
            }

            override suspend fun resolveBasic(
                song: Song,
                quality: AudioQuality,
            ): ResolvedSource {
                basicCalls++
                return ResolvedSource("https://x/basic.mp3")
            }
        }
        val resolver = UrlResolver(provider, searchStub())
        val cached = resolver.resolve(
            song("pf1"), AudioQuality.HIGH, scope = CandidateScope.PREFETCH,
        )
        assertEquals("https://x/basic.mp3", cached.url)
        assertEquals(1, basicCalls)
        assertEquals(0, planCalls)
    }

    @Test
    fun attemptBudget_directMin25s_gatewayAlwaysNull() {
        // 网关恒 null 不封顶（旧口径守卫）：任何通道剩余都不给预算
        assertNull(ResolveRace.attemptBudgetMs(ResolveChannel.GATEWAY, 1L))
        assertNull(
            ResolveRace.attemptBudgetMs(ResolveChannel.GATEWAY, 999_999L),
        )
        // 直连单尝试 = min(25s, 通道剩余)
        assertEquals(
            20_500L,
            ResolveRace.attemptBudgetMs(ResolveChannel.DIRECT, 20_500L),
        )
        assertEquals(
            25_000L,
            ResolveRace.attemptBudgetMs(ResolveChannel.DIRECT, 30_000L),
        )
        assertEquals(
            1_000L,
            ResolveRace.attemptBudgetMs(ResolveChannel.DIRECT, 1_000L),
        )
        // 脚本通道原样用通道剩余，本批不动脚本口径
        assertEquals(
            30_000L,
            ResolveRace.attemptBudgetMs(ResolveChannel.CUSTOM, 30_000L),
        )
    }

    @Test
    fun crossTailSoftDeadline_boundaryAndManualExempt() {
        assertFalse(UrlResolver.crossTailDeadlineExceeded(0L, 59_999L, true))
        assertTrue(UrlResolver.crossTailDeadlineExceeded(0L, 60_000L, true))
        assertTrue(UrlResolver.crossTailDeadlineExceeded(0L, 60_001L, true))
        // 手动换源不吃软截止（用户点了就试，与手动不截断同口径）
        assertFalse(
            UrlResolver.crossTailDeadlineExceeded(0L, 600_000L, false),
        )
        assertEquals(60_000L, UrlResolver.CROSS_TAIL_SOFT_DEADLINE_MS)
    }

    @Test
    fun downgradeResult_dualWritten_actualQualityHitsCache() = runBlocking {
        var calls = 0
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                calls++
                ResolvedSource(
                    url = "https://x/a.mp3",
                    headers = mapOf("Referer" to "https://ref/"),
                    actualQuality = AudioQuality.STANDARD,
                )
            },
        )
        resolver.resolve(song("1"), AudioQuality.HIGH)
        // 实际档键也有一份：之后按 STANDARD 请求直接命中不打网络
        assertEquals(
            "https://x/a.mp3",
            resolver.peek(UrlResolver.keyOf("NETEASE|1", AudioQuality.STANDARD))?.url,
        )
        resolver.resolve(song("1"), AudioQuality.STANDARD)
        assertEquals(1, calls)
        // invalidate 请求档：实际档别名一起失效，坏链不能借别名复活
        resolver.invalidate("NETEASE|1", AudioQuality.HIGH)
        assertNull(resolver.peek(UrlResolver.keyOf("NETEASE|1", AudioQuality.HIGH)))
        assertNull(
            resolver.peek(UrlResolver.keyOf("NETEASE|1", AudioQuality.STANDARD)),
        )
        assertTrue(resolver.headersFor("https://x/a.mp3").isEmpty())
        // 反向：invalidate 实际档，请求档条目一起失效
        resolver.resolve(song("1"), AudioQuality.HIGH)
        assertEquals(2, calls)
        resolver.invalidate("NETEASE|1", AudioQuality.STANDARD)
        assertNull(resolver.peek(UrlResolver.keyOf("NETEASE|1", AudioQuality.HIGH)))
        assertNull(
            resolver.peek(UrlResolver.keyOf("NETEASE|1", AudioQuality.STANDARD)),
        )
    }

    @Test
    fun upgradeResult_notAliasedUpward() = runBlocking {
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                ResolvedSource(
                    url = "https://x/a.flac",
                    actualQuality = AudioQuality.FLAC,
                )
            },
        )
        resolver.resolve(song("1"), AudioQuality.HIGH)
        // 只降档双写：实际档高于请求档不向上别名污染高档键
        assertNull(resolver.peek(UrlResolver.keyOf("NETEASE|1", AudioQuality.FLAC)))
        assertEquals(
            "https://x/a.flac",
            resolver.peek(UrlResolver.keyOf("NETEASE|1", AudioQuality.HIGH))?.url,
        )
    }

    @Test
    fun ekey_carriedThroughCacheVerbatim() = runBlocking {
        // ekey 只在内存管道里原样透传（不落盘、不进日志），
        // 加密标记照旧只作兜底排序依据
        val resolver = UrlResolver(
            PlayUrlProvider { _, _ ->
                ResolvedSource(
                    url = "https://x/a.m4a",
                    encrypted = true,
                    actualQuality = AudioQuality.STANDARD,
                    ekey = " verbatim-key ",
                )
            },
        )
        val cached = resolver.resolve(song("ekey1"), AudioQuality.STANDARD)
        assertEquals(" verbatim-key ", cached.ekey)
        assertTrue(cached.encrypted)
        assertEquals(" verbatim-key ", cached.copy(attempt = null).ekey)
    }

    @Test
    fun resolveNextCandidate_streamDead_continuesQueueUntilExhausted() = runBlocking {
        // 谁能出声放谁：跨平台候选链拉流死了不收尾，续试队列下一个候选；
        // 队列走完如实返回 null（播放器收尾报错，不假播、不重走坏链）
        val target = Song(
            id = "wy1", title = "晴天", artist = "周杰伦",
            durationMs = 269_000L, source = MusicPlatform.NETEASE,
        )
        var calls = 0
        val resolver = UrlResolver(
            PlayUrlProvider { song, _ ->
                calls++
                if (song.source == MusicPlatform.NETEASE) {
                    throw IllegalStateException("网易云无链")
                }
                ResolvedSource("https://x/${song.source.name}.mp3")
            },
            searchStub(),
        )
        val first = resolver.resolve(target, AudioQuality.HIGH)
        assertTrue(first.actualSource != MusicPlatform.NETEASE)
        val seen = mutableSetOf(first.url)
        var next = resolver.resolveNextCandidate(target, AudioQuality.HIGH)
        while (next != null) {
            assertTrue(seen.add(next.url))
            next = resolver.resolveNextCandidate(target, AudioQuality.HIGH)
        }
        // 候选队列有界：原平台 1 次 + 跨平台候选至多 MAX_AUTO_CROSS_TRIES 次
        assertTrue(calls <= 1 + UrlResolver.MAX_AUTO_CROSS_TRIES)
        assertTrue(seen.size >= 2)
    }

    @Test
    fun resolveCrossTail_streamDeadAfterPlan_triesOtherPlatformOnce() = runBlocking {
        // 原平台拿到链但拉流死（解密后仍播不出）：计划走完后跨平台
        // 尾部必须还能走，不能直接收尾；同一回合只走一遍防刷请求。
        val target = Song(
            id = "wy2", title = "晴天", artist = "周杰伦",
            durationMs = 269_000L, source = MusicPlatform.NETEASE,
        )
        val resolver = UrlResolver(
            PlayUrlProvider { song, _ ->
                ResolvedSource("https://x/${song.source.name}.mp3")
            },
            searchStub(),
        )
        val cross = resolver.resolveCrossTail(target, AudioQuality.HIGH)
        assertTrue(cross != null)
        assertTrue(cross!!.actualSource != MusicPlatform.NETEASE)
        assertNull(resolver.resolveCrossTail(target, AudioQuality.HIGH))
    }
}
