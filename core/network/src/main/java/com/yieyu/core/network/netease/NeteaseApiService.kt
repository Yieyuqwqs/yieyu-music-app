package com.yieyu.core.network.netease

import retrofit2.http.GET
import retrofit2.http.Query

/**
 * 对接 NeteaseCloudMusicApi（Binaryify）风格的公开服务：
 * 部署在任意自建地址即可用，本工程不内置任何平台密钥。
 */
interface NeteaseApiService {

    @GET("search")
    suspend fun search(
        @Query("keywords") keyword: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): NeteaseSearchResponse

    @GET("song/url")
    suspend fun songUrl(
        @Query("id") songId: String,
        @Query("br") bitrate: Int,
    ): NeteaseSongUrlResponse

    @GET("lyric")
    suspend fun lyric(
        @Query("id") songId: String,
    ): NeteaseLyricResponse
}
