package com.yieyu.core.network.netease

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/**
 * 网易云直连客户端（weapi），不依赖任何第三方代理服务。
 * 注意：这是非官方接口，仅个人学习使用；接口随时可能变更或要求登录。
 */
class NeteaseWeapiClient(
    private val client: OkHttpClient,
) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun search(
        keyword: String,
        page: Int,
        pageSize: Int,
        ) = post(
        path = "/weapi/cloudsearch/get/web",
        payload = buildJsonObject {
            put("s", keyword)
            put("type", "1")
            put("limit", pageSize.toString())
            put("offset", ((page.coerceAtLeast(1) - 1) * pageSize).toString())
            put("total", "true")
            put("csrf_token", "")
        },
    ).let { raw -> json.decodeFromString<NeteaseSearchResponse>(raw) }

    suspend fun songUrl(
        songId: String,
        level: String,
    ): NeteaseSongUrlResponse = post(
        path = "/weapi/song/enhance/player/url/v1",
        payload = buildJsonObject {
            put("ids", "[$songId]")
            put("level", level)
            put("encodeType", "flac")
            put("csrf_token", "")
        },
    ).let { raw -> json.decodeFromString<NeteaseSongUrlResponse>(raw) }

    suspend fun lyric(songId: String): NeteaseLyricResponse = post(
        path = "/weapi/song/lyric",
        payload = buildJsonObject {
            put("id", songId)
            put("lv", "-1")
            put("kv", "-1")
            put("tv", "-1")
            put("csrf_token", "")
        },
    ).let { raw -> json.decodeFromString<NeteaseLyricResponse>(raw) }

    private suspend fun post(path: String, payload: JsonObject): String = withContext(Dispatchers.IO) {
        val (params, encSecKey) = WeapiCrypto.encrypt(payload.toString())

        val body = FormBody.Builder()
            .add("params", params)
            .add("encSecKey", encSecKey)
            .build()

        val request = Request.Builder()
            .url("$BASE_URL$path".toHttpUrl())
            .post(body)
            .header("Referer", "https://music.163.com/")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/120.0.0.0 Mobile Safari/537.36",
            )
            .header("Cookie", "os=pc; appver=8.9.70; channel=netease; __remember_me=true")
            .header("Accept", "*/*")
            .build()

        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful && text.isBlank()) {
                throw IOException("平台返回 HTTP ${response.code}")
            }
            text
        }
    }

    private companion object {
        const val BASE_URL = "https://music.163.com"

        @Suppress("unused")
        fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
    }
}
