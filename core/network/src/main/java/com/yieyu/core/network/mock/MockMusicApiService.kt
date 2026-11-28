package com.yieyu.core.network.mock

import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import kotlinx.coroutines.delay

/**
 * 实现与真实接口完全一致的契约，只是数据来源换成内存。
 * 打开方式：core/network/build.gradle.kts 里的 USE_MOCK_API = true（默认）。
 */
class MockMusicApiService : MusicApiService {

    override suspend fun search(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): SearchResponseEntity {
        delay(350L)
        val matched = MockData.songs.filter { song ->
            val hitTitle = song.name.orEmpty().contains(keyword, ignoreCase = true)
            val hitArtist = song.artists.any { it.name.orEmpty().contains(keyword, ignoreCase = true) }
            keyword.isBlank() || hitTitle || hitArtist
        }
        // 没命中时回落全量，方便随便输关键字就能点歌演示
        val pageItems = matched.ifEmpty { MockData.songs }
            .drop(((page - 1).coerceAtLeast(0)) * pageSize)
            .take(pageSize)
        return SearchResponseEntity(code = 0, songs = pageItems, total = pageItems.size)
    }

    override suspend fun getPlayUrl(songId: String, quality: String): PlayUrlResponseEntity {
        delay(200L)
        if (MockData.songs.none { it.id == songId }) {
            return PlayUrlResponseEntity(code = 404, message = "Mock 里没有这首歌：$songId")
        }
        return PlayUrlResponseEntity(
            code = 0,
            url = MockData.audioUrl(songId),
            quality = quality,
        )
    }

    override suspend fun getLyric(songId: String): LyricResponseEntity {
        delay(120L)
        return LyricResponseEntity(code = 0, raw = MockData.LRC)
    }
}
