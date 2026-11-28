package com.yieyu.core.network.netease

import kotlinx.serialization.Serializable

/** 网易云「明文旧接口」返回体（已实测：search / song/detail / enhance/player/url / lyric） */

@Serializable
data class NeteaseSearchResponse(
    val code: Int? = null,
    val result: NeteaseSearchResult? = null,
)

@Serializable
data class NeteaseSearchResult(
    val songs: List<NeteaseSearchSong> = emptyList(),
    val songCount: Int = 0,
)

@Serializable
data class NeteaseSearchSong(
    val id: Long,
    val name: String? = null,
    val duration: Long = 0L,
    val artists: List<NeteaseArtist> = emptyList(),
    val album: NeteaseAlbumBrief? = null,
)

@Serializable
data class NeteaseArtist(
    val id: Long? = null,
    val name: String? = null,
)

@Serializable
data class NeteaseAlbumBrief(
    val id: Long? = null,
    val name: String? = null,
)

@Serializable
data class NeteaseDetailResponse(
    val songs: List<NeteaseSongDetail> = emptyList(),
)

@Serializable
data class NeteaseSongDetail(
    val id: Long,
    val name: String? = null,
    val duration: Long = 0L,
    val artists: List<NeteaseArtist> = emptyList(),
    val album: NeteaseAlbumDetail? = null,
)

@Serializable
data class NeteaseAlbumDetail(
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
    val level: String? = null,
    val type: String? = null,
    val code: Int? = null,
)

@Serializable
data class NeteaseLyricResponse(
    val code: Int? = null,
    val lrc: NeteaseLrc? = null,
)

@Serializable
data class NeteaseLrc(
    val version: Int? = null,
    val lyric: String? = null,
)

@Serializable
data class NeteaseSuggestResponse(
    val code: Int? = null,
    val result: NeteaseSuggestResult? = null,
)

@Serializable
data class NeteaseSuggestResult(
    val songs: List<NeteaseSuggestItem> = emptyList(),
    val artists: List<NeteaseSuggestItem> = emptyList(),
    val albums: List<NeteaseSuggestItem> = emptyList(),
)

@Serializable
data class NeteaseSuggestItem(
    val id: Long? = null,
    val name: String? = null,
)
