package com.yieyu.core.network

import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import retrofit2.http.GET
import retrofit2.http.Query

/**
 * 全网络驱动：不做任何本地扫描（无 MediaStore），也不做任何 JS 解析。
 * 以下路径 / 参数按实际后端契约替换，其余层无需改动。
 */
interface MusicApiService {

    @GET("v1/search")
    suspend fun search(
        @Query("keyword") keyword: String,
        @Query("page") page: Int,
        @Query("pageSize") pageSize: Int,
    ): SearchResponseEntity

    @GET("v1/song/url")
    suspend fun getPlayUrl(
        @Query("id") songId: String,
        @Query("quality") quality: String,
    ): PlayUrlResponseEntity

    @GET("v1/song/lyric")
    suspend fun getLyric(
        @Query("id") songId: String,
    ): LyricResponseEntity
}
