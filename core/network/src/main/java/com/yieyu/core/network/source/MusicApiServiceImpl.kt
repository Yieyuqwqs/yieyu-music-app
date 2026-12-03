package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.network.config.RemoteConfigRepository
import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.model.AlbumEntity
import com.yieyu.core.network.model.ArtistEntity
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import com.yieyu.core.network.model.SongEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 网络层装配：
 *
 * - **搜索 / 联想 / 歌词**：[NeteaseApi]（客户端自己做，不需要密钥）
 * - **id → 直链**：[ResolveClient]（解析服务，需要 BASE_URL + API Key）
 *
 * 这也是「API 和 key 只负责解析音乐」这句需求的落点：除了解析直链，
 * 其它一切都不经过那台服务。
 */
@Singleton
class MusicApiServiceImpl @Inject constructor(
    private val netease: NeteaseApi,
    private val resolver: ResolveClient,
    private val settings: MusicSourceSettings,
    private val remoteConfig: RemoteConfigRepository,
) : MusicApiService {

    override suspend fun search(
        keyword: String,
        page: Int,
        pageSize: Int,
    ): SearchResponseEntity {
        // 热更新：远程配置可以一键关掉客户端搜索（比如上游接口整体挂了）
        if (!remoteConfig.searchEnabled()) {
            return SearchResponseEntity(code = 503, message = "搜索已被远程配置临时关闭，稍后再试")
        }
        val platform = settings.platform()
        if (!SourceProtocol.supportsClientSearch(platform)) {
            return SearchResponseEntity(code = 400, message = SourceProtocol.noSearchMessage(platform))
        }
        return try {
            val result = netease.search(keyword, page, pageSize)
            SearchResponseEntity(
                code = 0,
                songs = result.songs.map { it.toEntity() },
                total = result.total,
            )
        } catch (e: SourceError) {
            SearchResponseEntity(code = e.code, message = e.message)
        } catch (e: Exception) {
            SearchResponseEntity(code = 502, message = e.message ?: "搜索失败")
        }
    }

    override suspend fun suggestions(keyword: String): List<String> {
        if (!SourceProtocol.supportsClientSearch(settings.platform())) return emptyList()
        return runCatching { netease.suggest(keyword) }.getOrDefault(emptyList())
    }

    override suspend fun getPlayUrl(
        songId: String,
        quality: String,
        source: MusicPlatform,
    ): PlayUrlResponseEntity {
        val requested = AudioQuality.entries.firstOrNull { it.apiValue == quality } ?: AudioQuality.HIGH
        return try {
            // 用「歌自己的平台」，不是全局设置里的当前平台
            val resolved = resolver.resolve(source, songId, requested)
            PlayUrlResponseEntity(
                code = 0,
                url = resolved.url,
                quality = resolved.quality.apiValue,
                size = null,
                expiresAt = resolved.expiresAtMs,
                headers = emptyMap(),
                // 加密只作提示：交给播放器先试播，失败了再由播放器给出可解释的文案。
                // 以前这里直接 return 422 拒绝，等于把「可能能放」的歌一次性判死。
                encrypted = resolved.encrypted,
            )
        } catch (e: SourceError) {
            PlayUrlResponseEntity(code = e.code, message = e.message, quality = quality)
        } catch (e: Exception) {
            PlayUrlResponseEntity(code = 502, message = e.message ?: "解析失败", quality = quality)
        }
    }

    override suspend fun getLyric(songId: String): LyricResponseEntity = try {
        val lyric = netease.lyric(songId)
        if (lyric.lrc.isNullOrBlank()) {
            LyricResponseEntity(code = 404, message = "暂无歌词")
        } else {
            LyricResponseEntity(
                code = 0,
                raw = lyric.lrc,
                translationRaw = lyric.translation,
                wordRaw = lyric.yrc,
                romaRaw = lyric.roma,
            )
        }
    } catch (e: SourceError) {
        LyricResponseEntity(code = e.code, message = e.message)
    } catch (e: Exception) {
        LyricResponseEntity(code = 502, message = e.message ?: "歌词获取失败")
    }

    private fun NeteaseSong.toEntity(): SongEntity = SongEntity(
        id = id,
        name = name,
        artists = artist.split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { ArtistEntity(name = it) },
        album = album?.takeIf { it.isNotBlank() }?.let { AlbumEntity(name = it, coverUrl = cover) }
            ?: cover?.takeIf { it.isNotBlank() }?.let { AlbumEntity(name = null, coverUrl = it) },
        durationMs = durationMs,
    )
}
