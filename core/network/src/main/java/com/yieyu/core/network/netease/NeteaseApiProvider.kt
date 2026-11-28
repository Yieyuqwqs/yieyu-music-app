package com.yieyu.core.network.netease

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit

/** 网易云专用 Retrofit：补上 Referer / Cookie，baseUrl 固定 */
@Singleton
class NeteaseApiProvider @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
) {

    fun create(): NeteaseApiService {
        val neteaseClient = client.newBuilder()
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("Referer", "https://music.163.com/")
                        .header(
                            "User-Agent",
                            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
                        )
                        .header("Cookie", "os=pc; appver=8.9.70; channel=netease")
                        .build(),
                )
            }
            .build()

        return Retrofit.Builder()
            .baseUrl("https://music.163.com/")
            .client(neteaseClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(NeteaseApiService::class.java)
    }
}
