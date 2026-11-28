package com.yieyu.core.network.netease

import kotlinx.serialization.Serializable

/** NeteaseCloudMusicApi 风格返回体（/search、/song/url、/lyric） */
@Serializable
data class NeteaseSearchResponse(
    val code: Int? = null,
    val result: NeteaseSearchResult? = null,
)

@Serializable
data class NeteaseSearchResult(
    val songs: List<NeteaseSong> = emptyList(),
    val songCount: Int = 0,
)

@Serializable
data class NeteaseSong(
    val id: Long,
    val name: String? = null,
    val ar: List<NeteaseArtist> = emptyList(),
    val al: NeteaseAlbum? = null,
    val dt: Long = 0L,
)

@Serializable
data class NeteaseArtist(
    val id: Long? = null,
    val name: String? = null,
)

@Serializable
data class NeteaseAlbum(
    val id: Long? = null,
    val name: String? = null,
    val picUrl: String? = null,
)

@Serializable
data class NeteaseSongUrlResponse(
    val code: Int? = null,
    val data: List<NeteaseSongUrl> = emptyList(),
)

@Serializable
data class NeteaseSongUrl(
    val id: Long? = null,
    val url: String? = null,
    val br: Int? = null,
    val size: Long? = null,
    val code: Int? = null,
)

@Serializable
data class NeteaseLyricResponse(
    val code: Int? = null,
    val lrc: NeteaseLrc? = null,
    val tlyric: NeteaseLrc? = null,
)

@Serializable
data class NeteaseLrc(
    val version: Int? = null,
    val lyric: String? = null,
)
