package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MusicSourceConfig @Inject constructor(
    @ApplicationContext context: Context,
) : MusicSourceSettings {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun platform(): MusicPlatform {
        val raw = prefs.getString(KEY_PLATFORM, null) ?: BuildConfig.MUSIC_PROVIDER
        return runCatching { MusicPlatform.valueOf(raw.uppercase()) }
            .getOrDefault(MusicPlatform.NETEASE)
    }

    override fun update(platform: MusicPlatform) {
        prefs.edit().putString(KEY_PLATFORM, platform.name).apply()
    }

    private companion object {
        const val PREFS = "music_source"
        const val KEY_PLATFORM = "platform"
    }
}
