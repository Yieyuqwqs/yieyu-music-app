package com.yieyu.core.player.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.codec.PlaybackCodec
import com.yieyu.core.player.PlayMode
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

private val Context.playbackStore by preferencesDataStore(name = "playback_state")

/** 冷启动要恢复的东西 */
data class PlaybackSnapshot(
    val queue: List<Song>,
    val index: Int,
    val positionMs: Long,
    val playMode: PlayMode,
    val quality: AudioQuality,
    val gain: Float,
)

@Singleton
class PlaybackStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    suspend fun load(): PlaybackSnapshot? {
        val prefs = context.playbackStore.data.first()
        val queue = PlaybackCodec.decodeQueue(prefs[KEY_QUEUE])
        if (queue.isEmpty()) return null
        return PlaybackSnapshot(
            queue = queue,
            index = (prefs[KEY_INDEX] ?: 0).coerceIn(0, queue.lastIndex),
            positionMs = (prefs[KEY_POSITION] ?: 0L).coerceAtLeast(0L),
            playMode = prefs[KEY_PLAY_MODE]?.let { name ->
                runCatching { PlayMode.valueOf(name) }.getOrNull()
            } ?: PlayMode.LIST_LOOP,
            quality = prefs[KEY_QUALITY]?.let { name ->
                runCatching { AudioQuality.valueOf(name) }.getOrNull()
            } ?: AudioQuality.HIGH,
            gain = prefs[KEY_GAIN] ?: 1f,
        )
    }

    suspend fun save(snapshot: PlaybackSnapshot) {
        context.playbackStore.edit { prefs ->
            prefs[KEY_QUEUE] = PlaybackCodec.encodeQueue(snapshot.queue)
            prefs[KEY_INDEX] = snapshot.index
            prefs[KEY_POSITION] = snapshot.positionMs
            prefs[KEY_PLAY_MODE] = snapshot.playMode.name
            prefs[KEY_QUALITY] = snapshot.quality.name
            prefs[KEY_GAIN] = snapshot.gain
        }
    }

    private companion object {
        val KEY_QUEUE = stringPreferencesKey("queue")
        val KEY_INDEX = intPreferencesKey("index")
        val KEY_POSITION = longPreferencesKey("position_ms")
        val KEY_PLAY_MODE = stringPreferencesKey("play_mode")
        val KEY_QUALITY = stringPreferencesKey("quality")
        val KEY_GAIN = floatPreferencesKey("gain")
    }
}
