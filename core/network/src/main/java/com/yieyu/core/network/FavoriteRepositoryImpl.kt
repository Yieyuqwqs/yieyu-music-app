package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.codec.PlaybackCodec
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FavoriteRepositoryImpl @Inject constructor(
    @ApplicationContext context: Context,
) : FavoriteRepository {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun favorites(): List<Song> = PlaybackCodec.decodeQueue(prefs.getString(KEY, null))

    override fun isFavorite(songId: String): Boolean = favorites().any { it.id == songId }

    override fun toggle(song: Song) {
        val current = favorites()
        val updated = if (current.any { it.id == song.id }) {
            current.filterNot { it.id == song.id }
        } else {
            current + song
        }
        prefs.edit().putString(KEY, PlaybackCodec.encodeQueue(updated)).apply()
    }

    private companion object {
        const val PREFS = "favorites"
        const val KEY = "songs"
    }
}
