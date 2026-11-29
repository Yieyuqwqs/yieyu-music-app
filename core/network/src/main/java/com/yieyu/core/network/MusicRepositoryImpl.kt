package com.yieyu.core.network

import com.yieyu.core.domain.lyric.LyricParser
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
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
) : MusicRepository {

    override suspend fun search(keyword: String, page: Int, pageSize: Int): List<Song> {
        // 搜索走哪个平台，就在这一刻把它**刻到每首歌上**；之后切平台不影响已搜到的歌
        val source = sourceSettings.platform()
        val response = api.search(keyword, page, pageSize)
        if (!isSuccess(response.code)) {
            throw ApiException(response.code, response.message ?: "搜索失败")
        }
        return response.songs.map { it.toDomain(source) }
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

    override suspend fun suggestions(keyword: String): List<String> =
        runCatching { api.suggestions(keyword) }.getOrDefault(emptyList())

    override suspend fun getLyric(songId: String): Lyric {
        val response = api.getLyric(songId)
        if (!isSuccess(response.code)) {
            throw ApiException(response.code, response.message ?: "获取歌词失败")
        }
        // 首选 C 解析器（JNI），不可用时回落到 Kotlin 解析
        val parsed = lyricParser.parse(response.raw)
        val main = if (parsed.lines.isNotEmpty()) parsed else response.toDomain()

        // 译文同样交给 C 解析器，再按时间对齐合并（纯领域逻辑，见 Lyric.withTranslation）
        val translationRaw = response.translationRaw
        if (translationRaw.isNullOrBlank() || main.lines.isEmpty()) return main
        val translation = lyricParser.parse(translationRaw)
        return if (translation.lines.isEmpty()) main else main.withTranslation(translation)
    }

    private fun isSuccess(code: Int): Boolean = code == 0 || code == 200
}
