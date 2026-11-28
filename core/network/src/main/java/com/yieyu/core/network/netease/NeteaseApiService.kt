package com.yieyu.core.network.netease

import retrofit2.http.GET
import retrofit2.http.Query

/**
 * 网易云明文接口（无需加密、已实测可用）。
 * 只用于个人学习；接口随时可能变化或要求登录。
 */
interface NeteaseApiService {

    @GET("api/search/get")
    suspend fun search(
        @Query("s") keyword: String,
        @Query("type") type: Int = 1,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): NeteaseSearchResponse

    /** ids 形如 [123,456] */
    @GET("api/song/detail")
    suspend fun songDetail(
        @Query("ids") ids: String,
    ): NeteaseDetailResponse

    @GET("api/song/enhance/player/url")
    suspend fun songUrl(
        @Query("ids") ids: String,
        @Query("br") bitrate: Int,
    ): NeteaseSongUrlResponse

    @GET("api/search/suggest/web")
    suspend fun suggest(
        @Query("s") keyword: String,
    ): NeteaseSuggestResponse

    @GET("api/song/lyric")
    suspend fun lyric(
        @Query("id") songId: String,
        @Query("lv") lv: Int = -1,
        @Query("kv") kv: Int = -1,
        @Query("tv") tv: Int = -1,
    ): NeteaseLyricResponse
}
