package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.CatalogEntry
import com.yieyu.core.domain.model.CatalogSearchPage
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.config.RemoteConfigRepository
import com.yieyu.core.network.model.AlbumEntity
import com.yieyu.core.network.model.ArtistEntity
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import com.yieyu.core.network.model.SongEntity
import javax.inject.Inject
import javax.inject.Singleton

/** 网络层装配与分发：搜索 / 联想 / 歌词 / 封面：各平台 [PlatformSearchProvider
 * ] 客户端直连公开接口，不需要密钥。 */
@Singleton
class MusicApiServiceImpl @Inject constructor(
    netease: NeteaseSearchProvider,
    kuwo: KuwoSearchProvider,
    kugou: KugouSearchProvider,
    qq: QqSearchProvider,
    bilibili: BilibiliSearchProvider,
    qishui: QishuiSearchProvider,
    joox: JooxSearchProvider,
    private val resolver: ResolveClient,
    private val remoteConfig: RemoteConfigRepository,
) : MusicApiService {

    private val providers: Map<MusicPlatform, PlatformSearchProvider> =
        listOf(netease, kuwo, kugou, qq, bilibili, qishui, joox).associateBy { it.platform }

    override suspend fun search(
        keyword: String,
        page: Int,
        pageSize: Int,
        platform: MusicPlatform,
    ): SearchResponseEntity {
        searchRejection(keyword, "搜索关键词是空的", platform)
            ?.let { return it }
        val provider = providers[platform]
            ?: return SearchResponseEntity(code = 400, message = SourceProtocol.noSearchMessage(platform))
        return try {
            val result = provider.search(keyword, page, pageSize)
            SearchResponseEntity(
                code = 0,
                songs = result.songs.map { it.toEntity() },
                total = result.total,
                hasMore = result.hasMore,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SourceError) {
            SearchResponseEntity(code = e.code, message = e.message)
        } catch (e: Exception) {
            SearchResponseEntity(code = 502, message = e.message ?: "搜索失败")
        }
    }

    override suspend fun searchByLyric(
        fragment: String,
        pageSize: Int,
        platform: MusicPlatform,
    ): SearchResponseEntity {
        searchRejection(fragment, "歌词片段是空的", platform)
            ?.let { return it }
        val provider = providers[platform]
            ?: return SearchResponseEntity(
                code = 400,
                message = SourceProtocol.noSearchMessage(platform),
            )
        return try {
            val result = provider.searchByLyric(fragment, pageSize)
            SearchResponseEntity(
                code = 0,
                songs = result.songs.map { it.toEntity() },
                total = result.total,
                hasMore = result.hasMore,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SourceError) {
            SearchResponseEntity(code = e.code, message = e.message)
        } catch (e: Exception) {
            SearchResponseEntity(code = 502, message = e.message ?: "歌词搜索失败")
        }
    }

    override fun searchKinds(platform: MusicPlatform): Set<SearchKind> =
        providers[platform]?.supportedSearchKinds ?: setOf(SearchKind.SONG)

    override suspend fun searchCatalog(
        keyword: String,
        kind: SearchKind,
        page: Int,
        pageSize: Int,
        platform: MusicPlatform,
    ): CatalogSearchPage<CatalogEntry> {
        // 未声明的类型不发请求：能力声明是唯一口径，UI 漏展示也不会误打
        val provider = providers[platform]
            ?.takeIf { kind in it.supportedSearchKinds && keyword.isNotBlank() }
            ?: return CatalogSearchPage()
        remoteConfig.searchEnabled(platform).takeIf { it }
            ?: throw SourceError(503, "${platform.label}搜索已被远程配置临时关闭，稍后再试")
        return when (kind) {
            SearchKind.SONG -> CatalogSearchPage()
            SearchKind.ALBUM -> provider.searchAlbums(keyword, page, pageSize)
                .mapEntries { CatalogEntry.Album(it) }
            SearchKind.ARTIST -> provider.searchArtists(keyword, page, pageSize)
                .mapEntries { CatalogEntry.Artist(it) }
            SearchKind.PLAYLIST -> provider.searchPlaylists(keyword, page, pageSize)
                .mapEntries { CatalogEntry.Playlist(it) }
        }
    }

    private fun <T> CatalogSearchPage<T>.mapEntries(
        wrap: (T) -> CatalogEntry,
    ): CatalogSearchPage<CatalogEntry> =
        CatalogSearchPage(items.map(wrap), total, hasNext)

    override suspend fun suggestions(keyword: String, platform: MusicPlatform): List<String> {
        keyword.takeIf {
            it.isNotBlank() && remoteConfig.searchEnabled(platform)
        } ?: return emptyList()
        val provider = providers[platform] ?: return emptyList()
        return try {
            provider.suggest(keyword)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun hotKeywords(): List<String> {
        // 热搜只有网易云匿名可得；远程配置关掉网易云搜索时一并停
        remoteConfig.searchEnabled(MusicPlatform.NETEASE).takeIf { it }
            ?: return emptyList()
        return try {
            providers[MusicPlatform.NETEASE]?.hotKeywords().orEmpty()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun getPlayUrl(
        songId: String,
        quality: String,
        source: MusicPlatform,
    ): PlayUrlResponseEntity = getPlayUrl(songId, quality, source, "", "", 0L)

    override suspend fun getPlayUrl(song: Song, quality: String): PlayUrlResponseEntity =
        getPlayUrl(
            song.id,
            quality,
            song.source,
            song.title,
            song.artist,
            song.durationMs / 1000L,
        )

    private suspend fun getPlayUrl(
        songId: String,
        quality: String,
        source: MusicPlatform,
        title: String,
        artist: String,
        durationSec: Long,
    ): PlayUrlResponseEntity {
        val requested = AudioQuality.entries.firstOrNull { it.apiValue == quality } ?: AudioQuality.HIGH
        return try {
            // 用「歌自己的平台」，不是全局设置里的当前平台
            val resolved = resolver.resolve(source, songId, requested, title, artist, durationSec)
            // 汽水网关直链实测是 CENC 加密：交给播放器只会解码失败，如实拒绝
            resolved.takeIf { source == MusicPlatform.QISHUI && it.encrypted }
                ?.let {
                    return PlayUrlResponseEntity(
                        code = 422,
                        message = "汽水网关直链是加密的，本机无法播放；登录汽水账号后可直连完整版",
                        quality = quality,
                    )
                }
            PlayUrlResponseEntity(
                code = 0,
                url = resolved.url,
                quality = resolved.quality.apiValue,
                size = null,
                expiresAt = resolved.expiresAtMs,
                headers = resolved.headers,
                // 其余平台加密只作提示：交给播放器先试播，失败了再由播放器给出可解释的文案。
                encrypted = resolved.encrypted,
                fallbackUrl = resolved.fallbackUrl,
                backupUrl = resolved.backupUrl,
                ekey = resolved.ekey,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SourceError) {
            PlayUrlResponseEntity(code = e.code, message = e.message, quality = quality)
        } catch (e: Exception) {
            PlayUrlResponseEntity(code = 502, message = e.message ?: "解析失败", quality = quality)
        }
    }

    override suspend fun getLyric(song: Song): LyricResponseEntity = try {
        val provider = providers[song.source]
        val lyric = provider?.lyric(song)
        // 只要有任何一种歌词形态就算有歌词：只有逐字/音译、没有行级 lrc 的歌
        // 以前被判 404，整份歌词被丢掉。
        lyric?.takeUnless { it.isEmpty }?.let {
            LyricResponseEntity(
                code = 0,
                raw = it.lrc,
                translationRaw = it.translation,
                wordRaw = it.word,
                wordFormat = it.wordFormat?.name,
                romaRaw = it.roma,
            )
        } ?: LyricResponseEntity(
            code = 404,
            message = listOfNotNull(
                "${song.source.label}未接入歌词".takeIf { provider == null },
                "暂无歌词",
            ).first(),
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: SourceError) {
        LyricResponseEntity(code = e.code, message = e.message)
    } catch (e: Exception) {
        LyricResponseEntity(code = 502, message = e.message ?: "歌词获取失败")
    }

    /** 搜索前置拒绝表：空词 400 优先于远程配置关闭 503（热更新关平台搜索） */
    private fun searchRejection(
        keyword: String,
        blankMessage: String,
        platform: MusicPlatform,
    ): SearchResponseEntity? = listOfNotNull(
        SearchResponseEntity(code = 400, message = blankMessage)
            .takeIf { keyword.isBlank() },
        SearchResponseEntity(
            code = 503,
            message = "${platform.label}搜索已被远程配置临时关闭，稍后再试",
        ).takeIf { !remoteConfig.searchEnabled(platform) },
    ).firstOrNull()

    private fun PlatformSong.toEntity(): SongEntity = SongEntity(
        id = id,
        name = name,
        artists = artists.map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapIndexed { index, name ->
                ArtistEntity(id = artistId.takeIf { index == 0 }, name = name)
            },
        album = AlbumEntity(
            id = albumId,
            name = album?.takeIf { it.isNotBlank() },
            coverUrl = cover,
        ).takeUnless {
            album.isNullOrBlank() && albumId.isNullOrBlank() && cover.isNullOrBlank()
        },
        durationMs = durationMs,
        altId = altId,
        releaseYear = releaseYear,
        tags = tags,
    )
}
