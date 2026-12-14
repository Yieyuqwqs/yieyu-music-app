package com.yieyu.core.network

import com.yieyu.core.domain.lyric.LyricParser
import com.yieyu.core.domain.lyric.WordLyricFormat
import com.yieyu.core.domain.lyric.withBorrowedWords
import com.yieyu.core.domain.lyric.withInterpolatedWords
import com.yieyu.core.domain.lyric.wordCoverage
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.CatalogEntry
import com.yieyu.core.domain.model.CatalogSearchPage
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.SongPage
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.ScriptContentProvider
import com.yieyu.core.domain.usecase.CrossSourceFinder
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.toDomain
import javax.inject.Inject

class ApiException(
    val code: Int,
    override val message: String,
) : RuntimeException(message)

/** 数据层实现：网络实体 -> 领域模型 */
class MusicRepositoryImpl @Inject constructor(
    private val api: MusicApiService,
    private val lyricParser: LyricParser,
    private val sourceSettings: MusicSourceSettings,
    // @JvmSuppressWildcards 不能省：Kotlin 协变 Set 裸写在 JVM 签名里是
    // Set<? extends …>。
    private val scriptProviders: Set<@JvmSuppressWildcards ScriptContentProvider> = emptySet(),
) : MusicRepository {

    override suspend fun search(
        keyword: String,
        page: Int,
        pageSize: Int,
        platform: MusicPlatform?,
    ): List<Song> {
        // 搜索走哪个平台，就在这一刻把它**刻到每首歌上**；之后切平台不影响已搜到的歌
        val kw = keyword.trim()
        if (kw.isEmpty()) throw ApiException(400, "搜索关键词是空的")
        val source = platform ?: sourceSettings.platform()
        val response = api.search(kw, page.coerceAtLeast(1), pageSize.coerceIn(1, 100), source)
        if (!isSuccess(response.code)) {
            throw ApiException(response.code, response.message ?: "搜索失败")
        }
        return response.songs.map { it.toDomain(source) }
            .filter { it.id.isNotBlank() }
            .distinctBy { it.source to it.id }
    }

    override suspend fun searchPage(
        keyword: String,
        page: Int,
        pageSize: Int,
        platform: MusicPlatform?,
    ): SongPage {
        val kw = keyword.trim()
        if (kw.isEmpty()) throw ApiException(400, "搜索关键词是空的")
        val source = platform ?: sourceSettings.platform()
        val size = pageSize.coerceIn(1, 100)
        val safePage = page.coerceAtLeast(1)
        val response = api.search(kw, safePage, size, source)
        if (!isSuccess(response.code)) {
            throw ApiException(response.code, response.message ?: "搜索失败")
        }
        val songs = response.songs.map { it.toDomain(source) }
            .filter { it.id.isNotBlank() }
            .distinctBy { it.source to it.id }
        // hasMore 口径：provider 明确声明优先（汽水无总数）；否则按平台绝对总数推导；
        // total 没给（0=未知）退回满页估法，不能把「不知道总数」当「到底了」截断分页
        val explicitHasMore = response.hasMore
        val hasMore = when {
            songs.isEmpty() -> false
            explicitHasMore != null -> explicitHasMore
            response.total > 0 -> safePage.toLong() * size < response.total
            else -> songs.size >= size
        }
        return SongPage(songs = songs, hasMore = hasMore)
    }

    override fun searchKinds(platform: MusicPlatform): Set<SearchKind> =
        api.searchKinds(platform)

    override suspend fun searchCatalog(
        keyword: String,
        kind: SearchKind,
        page: Int,
        pageSize: Int,
        platform: MusicPlatform?,
    ): CatalogSearchPage<CatalogEntry> {
        val kw = keyword.trim()
        if (kw.isEmpty() || kind == SearchKind.SONG) return CatalogSearchPage()
        val source = platform ?: sourceSettings.platform()
        return try {
            api.searchCatalog(kw, kind, page.coerceAtLeast(1), pageSize.coerceIn(1, 100), source)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: com.yieyu.core.network.source.SourceError) {
            throw ApiException(e.code, e.message)
        }
    }

    override suspend fun searchByLyric(
        fragment: String,
        pageSize: Int,
        platform: MusicPlatform,
    ): List<Song> {
        val kw = fragment.trim()
        if (kw.isEmpty()) throw ApiException(400, "歌词片段是空的")
        val response = api.searchByLyric(kw, pageSize.coerceIn(1, 100), platform)
        if (!isSuccess(response.code)) {
            throw ApiException(response.code, response.message ?: "歌词搜索失败")
        }
        return response.songs.map { it.toDomain(platform) }
            .filter { it.id.isNotBlank() }
            .distinctBy { it.source to it.id }
    }

    override suspend fun getPlayUrl(
        songId: String,
        quality: AudioQuality,
        source: MusicPlatform,
    ): PlayUrl {
        val response = api.getPlayUrl(songId, quality.apiValue, source)
        if (!isSuccess(response.code)) {
            throw ApiException(response.code, response.message ?: "获取播放地址失败")
        }
        return response.toDomain(quality)
    }

    override suspend fun getPlayUrl(song: Song, quality: AudioQuality): PlayUrl {
        val response = api.getPlayUrl(song, quality.apiValue)
        if (!isSuccess(response.code)) {
            throw ApiException(response.code, response.message ?: "获取播放地址失败")
        }
        return response.toDomain(quality)
    }

    override suspend fun suggestions(keyword: String, platform: MusicPlatform?): List<String> {
        if (keyword.isBlank()) return emptyList()
        return try {
            api.suggestions(keyword.trim(), platform ?: sourceSettings.platform())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun hotKeywords(): List<String> = try {
        api.hotKeywords()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    /** 歌词：先本平台（能用的接着用）。 */
    override suspend fun getLyric(song: Song): Lyric {
        val own = try {
            Result.success(parseLyric(api.getLyric(song)))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        val ownLyric = own.getOrNull()?.takeIf { it.lines.isNotEmpty() }
        if (ownLyric != null) {
            // 本平台只有行级（如 QQ）：跨平台同歌借逐字，借不到再行内插值
            val worded = when {
                ownLyric.wordCoverage() >= BORROW_COVERAGE_THRESHOLD -> ownLyric
                else -> borrowWords(song, ownLyric) ?: ownLyric
            }
            return worded.withInterpolatedWords()
        }
        // 脚本 lyric 动作：按歌自己的 id 取词，比跨平台同曲匹配更直接，
        // 排在跨平台之前；脚本没声明/没给出就继续原兜底链
        scriptLyric(song)?.let { return it.withInterpolatedWords() }
        crossPlatformLyric(song)?.let { return it.withInterpolatedWords() }
        return own.getOrThrow()
    }


    private suspend fun scriptLyric(song: Song): Lyric? {
        for (provider in scriptProviders) {
            val raw = try {
                provider.lyric(song)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: continue
            val parsed = lyricParser.parse(raw)
            if (parsed.lines.isNotEmpty()) return parsed
        }
        return null
    }

    private suspend fun crossPlatformLyric(song: Song): Lyric? =
        crossPlatformDonors(song).firstOrNull()

    /** 借字：候选 donor 的逐字搬到本平台行上，覆盖率过半才算借成。 */
    private suspend fun borrowWords(song: Song, own: Lyric): Lyric? =
        crossPlatformDonors(song)
            .filter { it.wordCoverage() > 0.0 }
            .map { own.withBorrowedWords(it) }
            .firstOrNull { it.wordCoverage() >= BORROW_COVERAGE_THRESHOLD }

    private suspend fun crossPlatformDonors(song: Song): List<Lyric> {
        if (song.title.isBlank()) return emptyList()
        val finder = CrossSourceFinder { platform, keyword ->
            search(keyword, page = 1, pageSize = 20, platform = platform)
        }
        val candidates = try {
            // 歌词跨平台兜底是自动路径：每平台只看前 5 条
            finder.find(song, auto = true).candidates
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        return candidates
            .filter { it.assessment.autoAcceptable && it.song.source.hasLyric }
            .take(MAX_LYRIC_CANDIDATES)
            .mapNotNull { candidate ->
                try {
                    parseLyric(api.getLyric(candidate.song))
                        .takeIf { it.lines.isNotEmpty() }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
    }

    private fun parseLyric(response: LyricResponseEntity): Lyric {
        if (!isSuccess(response.code)) {
            throw ApiException(response.code, response.message ?: "获取歌词失败")
        }
        // 优先级：逐字（yrc）> 行级（lrc，C 解析器）> 纯 Kotlin 兜底。
        // 拿不到逐字不能让歌词消失——这是降级链最容易被写错的地方。
        val format = WordLyricFormat.entries.firstOrNull { it.name == response.wordFormat }
        val worded = lyricParser.parseWords(response.wordRaw, format)
        val main = worded.takeIf { it.lines.isNotEmpty() }
            ?: lyricParser.parse(response.raw).takeIf { it.lines.isNotEmpty() }
            ?: response.toDomain()

        // 译文与音译都交给 C 解析器，再按时间对齐合并（纯领域逻辑，见 withTranslation / withRoma）
        // 两者独立：没有译文也要继续尝试音译，所以不能再"缺译文就 return"
        val merges: List<Pair<String?, (Lyric, Lyric) -> Lyric>> = listOf(
            response.translationRaw to { base, extra -> base.withTranslation(extra) },
            response.romaRaw to { base, extra -> base.withRoma(extra) },
        )
        return merges.fold(main) { merged, (raw, merge) ->
            raw?.takeIf { it.isNotBlank() && merged.lines.isNotEmpty() }
                ?.let { lyricParser.parse(it) }
                ?.takeIf { it.lines.isNotEmpty() }
                ?.let { merge(merged, it) } ?: merged
        }
    }

    private companion object {
        const val MAX_LYRIC_CANDIDATES = 3

        /** 逐字覆盖率低于此值就跨平台借字；借字结果也要达到此值才采用 */
        const val BORROW_COVERAGE_THRESHOLD = 0.5
    }

    private fun isSuccess(code: Int): Boolean = code == 0 || code == 200
}
