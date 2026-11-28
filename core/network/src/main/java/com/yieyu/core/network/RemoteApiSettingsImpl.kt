package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.network.source.SourceProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 网关地址 / 密钥的运行时配置（优先于 BuildConfig 里打包的默认值）。
 *
 * 地址在存储与读取时都会走 [SourceProtocol.normalizeBase]：
 * **用户不用填结尾斜杠**，粘进来带不带 `/api/v0` 都行，没写协议会自动补 `http://`。
 */
@Singleton
class RemoteApiSettingsImpl @Inject constructor(
    @ApplicationContext context: Context,
) : RemoteApiSettings {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun baseUrl(): String = normalize(prefs.getString(KEY_BASE_URL, null) ?: BuildConfig.MUSIC_API_BASE_URL)

    override fun apiKey(): String =
        (prefs.getString(KEY_API_KEY, null) ?: BuildConfig.MUSIC_API_KEY).trim()

    override fun keyHeader(): String =
        (prefs.getString(KEY_HEADER, null) ?: BuildConfig.MUSIC_API_KEY_HEADER)
            .ifBlank { DEFAULT_KEY_HEADER }

    override fun keyInQuery(): Boolean =
        prefs.getBoolean(KEY_IN_QUERY, BuildConfig.MUSIC_API_KEY_IN_QUERY)

    override fun isCustomized(): Boolean = prefs.contains(KEY_BASE_URL)

    override fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean) {
        prefs.edit()
            .putString(KEY_BASE_URL, normalize(baseUrl))
            .putString(KEY_API_KEY, apiKey.trim())
            .putString(KEY_HEADER, keyHeader.ifBlank { DEFAULT_KEY_HEADER })
            .putBoolean(KEY_IN_QUERY, keyInQuery)
            .apply()
    }

    override fun reset() {
        prefs.edit().clear().apply()
    }

    /** 空白/非法一律回落默认；返回的地址**不带**结尾斜杠（拼接由协议层统一负责） */
    private fun normalize(url: String): String {
        val candidate = url.trim().ifBlank { BuildConfig.MUSIC_API_BASE_URL.trim() }
        val normalized = SourceProtocol.normalizeBase(candidate)
        return normalized.ifBlank { DEFAULT_BASE_URL }
    }

    private companion object {
        const val PREFS = "remote_api"
        const val KEY_BASE_URL = "base_url"
        const val KEY_API_KEY = "api_key"
        const val KEY_HEADER = "key_header"
        const val KEY_IN_QUERY = "key_in_query"

        /** LX-Source 网关认这个头；IKUN 系把密钥放在 body 的 authst 里，用不到它 */
        const val DEFAULT_KEY_HEADER = "X-Request-Key"

        /** 默认指向本机 LX-Source 网关；用云端解析服务时在设置页改成 https://c.wwwweb.top */
        const val DEFAULT_BASE_URL = "http://127.0.0.1:1101"
    }
}
