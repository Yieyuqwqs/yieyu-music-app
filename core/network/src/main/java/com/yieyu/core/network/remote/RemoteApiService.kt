package com.yieyu.core.network.remote

import retrofit2.http.GET
import retrofit2.http.Query

/**
 * 对接自建音乐解析 API：
 * /search 搜索列表、/url 解析直链（不代理音频）、/lyric 歌词、/suggest 联想（可选）
 * 字段若与实际返回不同，只改 RemoteEntities.kt。
 */
interface RemoteApiService {

    @GET("search")
    suspend fun search(
        @Query("keyword") keyword: String,
        @Query("page") page: Int,
        @Query("pageSize") pageSize: Int,
        @Query("source") source: String,
    ): RemoteSearchResponse

    @GET("url")
    suspend fun playUrl(
        @Query("id") songId: String,
        @Query("quality") quality: String,
        @Query("source") source: String,
    ): RemoteUrlResponse

    @GET("lyric")
    suspend fun lyric(
        @Query("id") songId: String,
        @Query("source") source: String,
    ): RemoteLyricResponse

    @GET("suggest")
    suspend fun suggest(
        @Query("keyword") keyword: String,
        @Query("source") source: String,
    ): RemoteSuggestResponse
}
