package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.repository.RemoteApiSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RemoteApiSettingsImpl @Inject constructor(
    @ApplicationContext context: Context,
) : RemoteApiSettings {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun baseUrl(): String = prefs.getString(KEY_BASE_URL, null)
        ?: BuildConfig.MUSIC_API_BASE_URL

    override fun apiKey(): String = prefs.getString(KEY_API_KEY, null)
        ?: BuildConfig.MUSIC_API_KEY

    override fun keyHeader(): String = prefs.getString(KEY_HEADER, null)
        ?: BuildConfig.MUSIC_API_KEY_HEADER

    override fun keyInQuery(): Boolean =
        prefs.getBoolean(KEY_IN_QUERY, BuildConfig.MUSIC_API_KEY_IN_QUERY)

    override fun isCustomized(): Boolean = prefs.contains(KEY_BASE_URL)

    override fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean) {
        prefs.edit()
            .putString(KEY_BASE_URL, normalize(baseUrl))
            .putString(KEY_API_KEY, apiKey.trim())
            .putString(KEY_HEADER, keyHeader.ifBlank { "X-API-KEY" })
            .putBoolean(KEY_IN_QUERY, keyInQuery)
            .apply()
    }

    override fun reset() {
        prefs.edit().clear().apply()
    }

    private fun normalize(url: String): String {
        val trimmed = url.trim().ifBlank { BuildConfig.MUSIC_API_BASE_URL }
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    private companion object {
        const val PREFS = "remote_api"
        const val KEY_BASE_URL = "base_url"
        const val KEY_API_KEY = "api_key"
        const val KEY_HEADER = "key_header"
        const val KEY_IN_QUERY = "key_in_query"
    }
}
