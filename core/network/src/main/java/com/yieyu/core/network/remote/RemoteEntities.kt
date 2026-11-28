package com.yieyu.core.network.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 为了适配不同返回形状，同时接受 songs / data.songs / result.songs */
@Serializable
data class RemoteSearchResponse(
    val code: Int = 0,
    val message: String? = null,
    val total: Int = 0,
    val songs: List<RemoteSong> = emptyList(),
    val data: RemoteSearchData? = null,
    val result: RemoteSearchData? = null,
)

@Serializable
data class RemoteSearchData(
    val total: Int = 0,
    val songs: List<RemoteSong> = emptyList(),
    val list: List<RemoteSong> = emptyList(),
)

@Serializable
data class RemoteSong(
    val id: String? = null,
    val songId: String? = null,
    val name: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val artists: List<String> = emptyList(),
    val album: String? = null,
    val cover: String? = null,
    val pic: String? = null,
    @SerialName("durationMs") val durationMs: Long = 0L,
    val duration: Long = 0L,
)

@Serializable
data class RemoteUrlResponse(
    val code: Int = 0,
    val message: String? = null,
    val url: String? = null,
    val quality: String? = null,
    val size: Long? = null,
    /** 该直链需要的额外请求头（可选，返回什么就带什么） */
    val headers: Map<String, String> = emptyMap(),
    val data: RemoteUrlData? = null,
)

@Serializable
data class RemoteUrlData(
    val url: String? = null,
    val quality: String? = null,
    val size: Long? = null,
    val headers: Map<String, String> = emptyMap(),
)

@Serializable
data class RemoteLyricResponse(
    val code: Int = 0,
    val message: String? = null,
    val lrc: String? = null,
    val lyric: String? = null,
    val data: RemoteLyricData? = null,
)

@Serializable
data class RemoteLyricData(
    val lrc: String? = null,
    val lyric: String? = null,
)

@Serializable
data class RemoteSuggestResponse(
    val code: Int = 0,
    val suggestions: List<String> = emptyList(),
    val data: List<String> = emptyList(),
)
