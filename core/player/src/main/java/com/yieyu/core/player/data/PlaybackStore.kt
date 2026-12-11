package com.yieyu.core.player.data

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.codec.PlaybackCodec
import com.yieyu.core.domain.codec.PlaybackRestore
import com.yieyu.core.player.PlayMode
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * 播放状态落盘（进程死亡恢复的数据源）。
 *
 * 损坏自愈：文件被写坏（杀进程写一半、存储异常）时 DataStore 默认每次
 * 读写都抛 CorruptionException——恢复不了也就罢了，之后**永远落不了盘**，
 * 队列恢复功能悄悄死掉。ReplaceFileCorruptionHandler 让它退回空状态：
 * 这一次恢复降级为「无队列」，但下一次播放能正常落盘、再下次能恢复。
 */
private val Context.playbackStore by preferencesDataStore(
    name = "playback_state",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** 冷启动要恢复的东西 */
data class PlaybackSnapshot(
    val queue: List<Song>,
    val index: Int,
    val positionMs: Long,
    val playMode: PlayMode,
    val quality: AudioQuality,
    val gain: Float,
    /**
     * 落盘时是否有播放意图。冷启动自动出声要它与「启动后自动播放」
     * 设置同时成立（见 PlaybackRestore.shouldAutoPlay）：
     * 用户暂停后进程被杀，重启不该自作主张响起来。
     */
    val wasPlaying: Boolean = false,
)

@Singleton
class PlaybackStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    suspend fun load(): PlaybackSnapshot? {
        val prefs = context.playbackStore.data.first()
        val queue = PlaybackCodec.decodeQueue(prefs[KEY_QUEUE])
        if (queue.isEmpty()) return null
        // 下标用当前曲键重新定位：解码丢弃脏记录后下标会错位，
        // 只信下标会恢复到错的歌上（键缺失的老快照退回钳制下标）
        val index = PlaybackRestore.resolveIndex(
            queue = queue,
            storedIndex = prefs[KEY_INDEX] ?: 0,
            currentKey = prefs[KEY_CURRENT_KEY],
        )
        return PlaybackSnapshot(
            queue = queue,
            index = index,
            positionMs = PlaybackRestore.sanitizePosition(
                positionMs = prefs[KEY_POSITION] ?: 0L,
                durationMs = queue[index].durationMs,
            ),
            playMode = prefs[KEY_PLAY_MODE]?.let { name ->
                runCatching { PlayMode.valueOf(name) }.getOrNull()
            } ?: PlayMode.LIST_LOOP,
            quality = prefs[KEY_QUALITY]?.let { name ->
                runCatching { AudioQuality.valueOf(name) }.getOrNull()
            } ?: AudioQuality.HIGH,
            gain = (prefs[KEY_GAIN] ?: 1f).let { if (it.isFinite()) it else 1f },
            // 老快照没有 was_playing：按旧行为（开了自动播放就播）迁移，
            // 第一次新落盘后即以真实意图为准
            wasPlaying = prefs[KEY_WAS_PLAYING] ?: true,
        )
    }

    /** stop 时清盘：否则冷启动会把已停掉的队列复活 */
    suspend fun clear() {
        context.playbackStore.edit { it.clear() }
    }

    suspend fun save(snapshot: PlaybackSnapshot) {
        if (snapshot.queue.isEmpty()) {
            clear()
            return
        }
        val index = snapshot.index.coerceIn(0, snapshot.queue.lastIndex)
        context.playbackStore.edit { prefs ->
            prefs[KEY_QUEUE] = PlaybackCodec.encodeQueue(snapshot.queue)
            prefs[KEY_INDEX] = index
            prefs[KEY_CURRENT_KEY] = PlaybackRestore.keyOf(snapshot.queue[index])
            prefs[KEY_POSITION] = snapshot.positionMs.coerceAtLeast(0L)
            prefs[KEY_PLAY_MODE] = snapshot.playMode.name
            prefs[KEY_QUALITY] = snapshot.quality.name
            prefs[KEY_GAIN] = if (snapshot.gain.isFinite()) snapshot.gain else 1f
            prefs[KEY_WAS_PLAYING] = snapshot.wasPlaying
        }
    }

    /**
     * 只更新进度类字段（播放中周期落盘走这里）：队列没变时不重新
     * 编码整条队列。调用方必须保证队列已经完整 [save] 过一次，
     * 否则盘上没有队列、只有进度，恢复时 load() 会因队列空返回 null
     * （降级为不恢复，不会崩，但等于没落盘）。
     */
    suspend fun saveProgress(snapshot: PlaybackSnapshot) {
        if (snapshot.queue.isEmpty()) return
        val index = snapshot.index.coerceIn(0, snapshot.queue.lastIndex)
        context.playbackStore.edit { prefs ->
            prefs[KEY_INDEX] = index
            prefs[KEY_CURRENT_KEY] = PlaybackRestore.keyOf(snapshot.queue[index])
            prefs[KEY_POSITION] = snapshot.positionMs.coerceAtLeast(0L)
            prefs[KEY_PLAY_MODE] = snapshot.playMode.name
            prefs[KEY_QUALITY] = snapshot.quality.name
            prefs[KEY_GAIN] = if (snapshot.gain.isFinite()) snapshot.gain else 1f
            prefs[KEY_WAS_PLAYING] = snapshot.wasPlaying
        }
    }

    private companion object {
        val KEY_QUEUE = stringPreferencesKey("queue")
        val KEY_INDEX = intPreferencesKey("index")
        val KEY_CURRENT_KEY = stringPreferencesKey("current_key")
        val KEY_POSITION = longPreferencesKey("position_ms")
        val KEY_PLAY_MODE = stringPreferencesKey("play_mode")
        val KEY_QUALITY = stringPreferencesKey("quality")
        val KEY_GAIN = floatPreferencesKey("gain")
        val KEY_WAS_PLAYING = booleanPreferencesKey("was_playing")
    }
}
