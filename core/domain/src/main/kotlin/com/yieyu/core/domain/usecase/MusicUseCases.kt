package com.yieyu.core.domain.usecase

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.CatalogEntry
import com.yieyu.core.domain.model.CatalogSearchPage
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPage
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.util.safeResult
import javax.inject.Inject

class SearchMusicUseCase @Inject constructor(
    private val repository: MusicRepository,
) {
    suspend operator fun invoke(
        keyword: String,
        page: Int = 1,
        pageSize: Int = 30,
        platform: MusicPlatform? = null,
    ): Result<List<Song>> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return Result.success(emptyList())
        return safeResult { repository.search(trimmed, page, pageSize, platform) }
    }

    /** 带 hasMore（按平台总数推导）的分页版，搜索页加载更多用这个 */
    suspend fun page(
        keyword: String,
        page: Int = 1,
        pageSize: Int = 30,
        platform: MusicPlatform? = null,
    ): Result<SongPage> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return Result.success(SongPage())
        return safeResult { repository.searchPage(trimmed, page, pageSize, platform) }
    }

    fun kinds(platform: MusicPlatform): Set<SearchKind> = repository.searchKinds(platform)

    suspend fun catalog(
        keyword: String,
        kind: SearchKind,
        page: Int = 1,
        pageSize: Int = 30,
        platform: MusicPlatform? = null,
    ): Result<CatalogSearchPage<CatalogEntry>> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return Result.success(CatalogSearchPage())
        return safeResult {
            repository.searchCatalog(trimmed, kind, page, pageSize, platform)
        }
    }
}

class GetPlayUrlUseCase @Inject constructor(
    private val repository: MusicRepository,
) {
    /**
     * 取直链。
     *
     * 收整个 [Song] 而不是只有 id：解析必须用「歌自己的平台」（[Song.source]），
     * 只拿 id 就必然会退回全局平台设置，切平台即出错。
     */
    suspend operator fun invoke(
        song: Song,
        quality: AudioQuality = AudioQuality.HIGH,
    ): Result<PlayUrl> = safeResult { repository.getPlayUrl(song, quality) }

    /** 只为兼容还没改过来的旧调用点：默认按网易云解析 */
    suspend operator fun invoke(
        songId: String,
        quality: AudioQuality = AudioQuality.HIGH,
    ): Result<PlayUrl> = invoke(
        Song(id = songId, title = "", artist = "", source = MusicPlatform.NETEASE),
        quality,
    )
}

class GetLyricUseCase @Inject constructor(
    private val repository: MusicRepository,
) {
    /** 收整个 [Song]：歌词按歌自己的平台查，不再只拿 id 猜平台 */
    suspend operator fun invoke(song: Song): Result<Lyric> =
        safeResult { repository.getLyric(song) }

    /** 兼容旧调用点（播放页还没切过来）：只给 id 时按网易云查 */
    suspend operator fun invoke(songId: String): Result<Lyric> =
        safeResult { repository.getLyric(songId) }
}

class GetSuggestionsUseCase @Inject constructor(
    private val repository: MusicRepository,
) {
    suspend operator fun invoke(
        keyword: String,
        platform: MusicPlatform? = null,
    ): List<String> {
        val trimmed = keyword.trim()
        if (trimmed.length < 2) return emptyList()
        return try {
            repository.suggestions(trimmed, platform)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }
}

class GetHotKeywordsUseCase @Inject constructor(
    private val repository: MusicRepository,
) {
    /** 网易云热搜词；拿不到返回空，界面不编造 */
    suspend operator fun invoke(): List<String> = try {
        repository.hotKeywords()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }
}
