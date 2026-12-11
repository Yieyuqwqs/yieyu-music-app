package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.ObfuscatedStrings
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
        cleanCredential(prefs.getString(KEY_API_KEY, null)
            // 构建期注入的默认密钥以编码形态进 BuildConfig（dex 不落明文，见 build.gradle.kts）
            ?: ObfuscatedStrings.decode(BuildConfig.MUSIC_API_KEY_OBFUSCATED))

    override fun keyHeader(): String =
        cleanHeaderName(prefs.getString(KEY_HEADER, null) ?: BuildConfig.MUSIC_API_KEY_HEADER)

    override fun keyInQuery(): Boolean =
        prefs.getBoolean(KEY_IN_QUERY, BuildConfig.MUSIC_API_KEY_IN_QUERY)

    override fun isCustomized(): Boolean = prefs.contains(KEY_BASE_URL)

    override fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean) {
        prefs.edit().apply {
            // 地址清空 = 回到默认：以前会把默认地址当"用户自定义"存下来，
            // 之后默认地址变更也跟不上，isCustomized 还一直是 true。
            if (baseUrl.isBlank()) remove(KEY_BASE_URL) else putString(KEY_BASE_URL, normalize(baseUrl))
            putString(KEY_API_KEY, cleanCredential(apiKey))
            putString(KEY_HEADER, cleanHeaderName(keyHeader))
            putBoolean(KEY_IN_QUERY, keyInQuery)
        }.apply()
    }

    override fun reset() {
        // 只清解析服务相关配置
        prefs.edit()
            .remove(KEY_BASE_URL)
            .remove(KEY_API_KEY)
            .remove(KEY_HEADER)
            .remove(KEY_IN_QUERY)
            .apply()
    }

    override fun allowCleartext(): Boolean = prefs.getBoolean(KEY_ALLOW_CLEARTEXT, false)

    override fun updateAllowCleartext(value: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_CLEARTEXT, value).apply()
    }

    /**
     * 凭据清洗：去掉首尾空白和内部的控制字符（含换行）。
     * 密钥里混进换行会让 OkHttp 建请求时抛 IllegalArgumentException，
     * 表现成一句莫名其妙的「地址不合法」。
     */
    private fun cleanCredential(raw: String): String =
        raw.filter { !it.isISOControl() }.trim().take(MAX_CREDENTIAL_LENGTH)

    /** 请求头名必须是合法 token，否则回落默认头名 */
    private fun cleanHeaderName(raw: String): String {
        val name = raw.trim()
        return if (name.isNotEmpty() && name.all { it in HEADER_TOKEN_CHARS }) name else RemoteApiSettings.DEFAULT_KEY_HEADER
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

        /** 明文 http 开关：默认关，用户显式打开才放行（见 CleartextGuard） */
        const val KEY_ALLOW_CLEARTEXT = "allow_cleartext"

        /**
         * 默认解析服务。
         *
         * 以前默认是本机 LX-Source 网关（`http://127.0.0.1:1101`），
         * 但手机上没有那个网关，装完就是"连不上解析服务" —— 这才是"放不了歌"最省事的复现条件。
         * 现在默认直接指向实测可用的云端解析服务；要用自建网关再在设置里改。
         */
        const val DEFAULT_BASE_URL = "https://c.wwwweb.top"

        const val MAX_CREDENTIAL_LENGTH = 1024
        val HEADER_TOKEN_CHARS: Set<Char> =
            (('a'..'z') + ('A'..'Z') + ('0'..'9') + "!#\$%&'*+-.^_`|~".toList()).toSet()
    }
}
