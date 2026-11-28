package com.yieyu.core.network.remote

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import com.yieyu.core.network.BuildConfig
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit

/** 按 BuildConfig 注入 baseUrl + KEY（Header 或 Query 两种方式都支持） */
@Singleton
class RemoteApiProvider @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
) {

    fun create(): RemoteApiService {
        val key = BuildConfig.MUSIC_API_KEY
        val headerName = BuildConfig.MUSIC_API_KEY_HEADER
        val inQuery = BuildConfig.MUSIC_API_KEY_IN_QUERY

        val authInterceptor = Interceptor { chain ->
            val request = chain.request()
            val newRequest = if (key.isBlank()) {
                request
            } else if (inQuery) {
                val newUrl: HttpUrl = request.url.newBuilder().addQueryParameter("key", key).build()
                request.newBuilder().url(newUrl).build()
            } else {
                request.newBuilder().header(headerName, key).build()
            }
            chain.proceed(newRequest)
        }

        val apiClient = client.newBuilder().addInterceptor(authInterceptor).build()

        return Retrofit.Builder()
            .baseUrl(BuildConfig.MUSIC_API_BASE_URL.let { if (it.endsWith("/")) it else "$it/" })
            .client(apiClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(RemoteApiService::class.java)
    }
}
