package com.yieyu.core.network

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import com.yieyu.core.network.netease.NeteaseApiService
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit

/** 按 baseUrl 缓存 Retrofit，支持运行时换服务地址 */
@Singleton
class NeteaseApiFactory @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
) {

    private val cache = ConcurrentHashMap<String, NeteaseApiService>()

    fun create(baseUrl: String): NeteaseApiService {
        val normalized = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        return cache.getOrPut(normalized) {
            Retrofit.Builder()
                .baseUrl(normalized)
                .client(client)
                .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
                .build()
                .create(NeteaseApiService::class.java)
        }
    }
}
