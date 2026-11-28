package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.repository.MusicSource
import com.yieyu.core.domain.repository.MusicSourceSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MusicSourceConfig @Inject constructor(
    @ApplicationContext context: Context,
) : MusicSourceSettings {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun source(): MusicSource {
        val raw = prefs.getString(KEY_SOURCE, null) ?: BuildConfig.MUSIC_PROVIDER
        return runCatching { MusicSource.valueOf(raw.uppercase()) }
            .getOrDefault(MusicSource.MOCK)
    }

    override fun baseUrl(): String = prefs.getString(KEY_BASE_URL, null)
        ?: BuildConfig.NETEASE_BASE_URL

    override fun update(source: MusicSource, baseUrl: String) {
        prefs.edit()
            .putString(KEY_SOURCE, source.name)
            .putString(KEY_BASE_URL, normalizeBaseUrl(baseUrl))
            .apply()
    }

    private fun normalizeBaseUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return BuildConfig.NETEASE_BASE_URL
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    private companion object {
        const val PREFS = "music_source"
        const val KEY_SOURCE = "source"
        const val KEY_BASE_URL = "base_url"
    }
}
