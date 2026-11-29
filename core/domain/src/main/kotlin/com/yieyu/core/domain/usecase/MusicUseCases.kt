package com.yieyu.core.domain.usecase

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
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
    ): Result<List<Song>> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return Result.success(emptyList())
        return safeResult { repository.search(trimmed, page, pageSize) }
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
    ): Result<PlayUrl> = safeResult { repository.getPlayUrl(song.id, quality, song.source) }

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
    suspend operator fun invoke(songId: String): Result<Lyric> =
        safeResult { repository.getLyric(songId) }
}

class GetSuggestionsUseCase @Inject constructor(
    private val repository: MusicRepository,
) {
    suspend operator fun invoke(keyword: String): List<String> {
        val trimmed = keyword.trim()
        if (trimmed.length < 2) return emptyList()
        return runCatching { repository.suggestions(trimmed) }.getOrDefault(emptyList())
    }
}
