package com.yieyu.core.network.remote

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import com.yieyu.core.domain.repository.RemoteApiSettings
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit

/**
 * 按当前配置构建 Retrofit；baseUrl 非法时回落到占位地址，
 * 保证「未配置 API」只会导致请求失败，而不会启动崩溃。
 */
@Singleton
class RemoteApiProvider @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val settings: RemoteApiSettings,
) {

    private val cache = ConcurrentHashMap<String, RemoteApiService>()

    fun create(): RemoteApiService {
        val baseUrl = safeBaseUrl()
        val key = settings.apiKey()
        val headerName = settings.keyHeader()
        val inQuery = settings.keyInQuery()
        val signature = "$baseUrl|$key|$headerName|$inQuery"

        return cache.getOrPut(signature) {
            val authInterceptor = Interceptor { chain ->
                val request = chain.request()
                val newRequest = when {
                    key.isBlank() -> request
                    inQuery -> {
                        val newUrl: HttpUrl = request.url.newBuilder()
                            .addQueryParameter("key", key)
                            .build()
                        request.newBuilder().url(newUrl).build()
                    }
                    else -> request.newBuilder().header(headerName, key).build()
                }
                chain.proceed(newRequest)
            }

            val apiClient = client.newBuilder().addInterceptor(authInterceptor).build()

            Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(apiClient)
                .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
                .build()
                .create(RemoteApiService::class.java)
        }
    }

    private fun safeBaseUrl(): String {
        val raw = settings.baseUrl().trim()
        val candidate = if (raw.endsWith("/")) raw else "$raw/"
        return if (candidate.toHttpUrlOrNull() != null) candidate else FALLBACK_BASE_URL
    }

    private companion object {
        const val FALLBACK_BASE_URL = "https://api.invalid.local/"
    }
}
