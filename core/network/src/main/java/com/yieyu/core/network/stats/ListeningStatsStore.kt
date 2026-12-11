package com.yieyu.core.network.stats

import android.content.Context
import com.yieyu.core.domain.model.DayPlayStat
import com.yieyu.core.domain.model.ListeningStatsLogic
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPlayStat
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.network.persistence.SongDto
import com.yieyu.core.network.persistence.toDomainOrNull
import com.yieyu.core.network.persistence.toDto
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 听歌统计落盘：SharedPreferences 里一份 JSON。
 *
 * 用 SharedPreferences 而不是 DataStore：写入已被上层节流到
 * 「切歌/暂停/每 30 秒」，apply() 异步落盘足够；启动同步读一次，
 * 统计页首帧就是真数据。读坏了退回空统计，绝不让首页因此崩掉。
 */
@Singleton
class ListeningStatsStore @Inject constructor(
    @ApplicationContext context: Context,
) : ListeningStatsRepository {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _snapshot = MutableStateFlow(load())
    override val snapshot: StateFlow<ListeningStatsSnapshot> = _snapshot.asStateFlow()

    override fun recordListening(
        song: Song,
        listenedDeltaMs: Long,
        effectivePlay: Boolean,
        dayStartMs: Long,
        nowMs: Long,
        hourOfDay: Int,
    ) {
        val next = _snapshot.updateAndGet { current ->
            ListeningStatsLogic.applyListening(
                snapshot = current,
                song = song,
                listenedDeltaMs = listenedDeltaMs,
                effectivePlay = effectivePlay,
                dayStartMs = dayStartMs,
                nowMs = nowMs,
                hourOfDay = hourOfDay,
            )
        }
        persist(next)
    }

    override fun clear() {
        _snapshot.value = ListeningStatsSnapshot()
        prefs.edit().remove(KEY).apply()
    }

    private fun load(): ListeningStatsSnapshot {
        val raw = prefs.getString(KEY, null) ?: return ListeningStatsSnapshot()
        val dto = runCatching { json.decodeFromString<StatsDto>(raw) }.getOrNull()
            ?: return ListeningStatsSnapshot()
        if (dto.version > VERSION) return ListeningStatsSnapshot()
        return ListeningStatsLogic.sanitize(
            ListeningStatsSnapshot(
                songs = dto.songs.mapNotNull { entry ->
                    entry.song.toDomainOrNull()?.let { song ->
                        SongPlayStat(
                            song = song,
                            playCount = entry.playCount,
                            listenedMs = entry.listenedMs,
                            lastPlayedAt = entry.lastPlayedAt,
                        )
                    }
                },
                days = dto.days.map {
                    DayPlayStat(
                        dayStartMs = it.dayStartMs,
                        listenedMs = it.listenedMs,
                        playCount = it.playCount,
                        nightListenedMs = it.nightListenedMs,
                        morningListenedMs = it.morningListenedMs,
                    )
                },
            ),
        )
    }

    private fun persist(snapshot: ListeningStatsSnapshot) {
        val text = runCatching {
            json.encodeToString(
                StatsDto(
                    version = VERSION,
                    songs = snapshot.songs.map {
                        SongStatDto(
                            song = it.song.toDto(),
                            playCount = it.playCount,
                            listenedMs = it.listenedMs,
                            lastPlayedAt = it.lastPlayedAt,
                        )
                    },
                    days = snapshot.days.map {
                        DayStatDto(
                            dayStartMs = it.dayStartMs,
                            listenedMs = it.listenedMs,
                            playCount = it.playCount,
                            nightListenedMs = it.nightListenedMs,
                            morningListenedMs = it.morningListenedMs,
                        )
                    },
                ),
            )
        }.getOrNull() ?: return
        prefs.edit().putString(KEY, text).apply()
    }

    private companion object {
        const val PREFS = "listening_stats"
        const val KEY = "stats_json_v1"
        const val VERSION = 1
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}

@Serializable
internal data class StatsDto(
    val version: Int = 1,
    val songs: List<SongStatDto> = emptyList(),
    val days: List<DayStatDto> = emptyList(),
)

@Serializable
internal data class SongStatDto(
    val song: SongDto = SongDto(),
    val playCount: Int = 0,
    val listenedMs: Long = 0L,
    val lastPlayedAt: Long = 0L,
)

@Serializable
internal data class DayStatDto(
    val dayStartMs: Long = 0L,
    val listenedMs: Long = 0L,
    val playCount: Int = 0,
    // 深夜/清晨时长：旧数据没有这两键，默认 0（不回填猜测）
    val nightListenedMs: Long = 0L,
    val morningListenedMs: Long = 0L,
)
