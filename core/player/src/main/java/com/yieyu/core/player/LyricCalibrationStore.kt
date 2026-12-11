package com.yieyu.core.player

import android.content.Context
import com.yieyu.core.domain.util.LyricCalibration
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 歌词校准的持久化（每首歌一份，键 = source|id 复合键）。
 *
 * 内存里只留「当前正在校准/播放的这一首」的校准值 + 版本号，
 * 不把全部歌曲的校准装进内存（内存小）；落盘用 SharedPreferences
 * 一歌一条紧凑编码（见 [LyricCalibration.encode]）。
 *
 * [revision] 每改一次 +1：NowPlayingLyricStore 订阅它，
 * 校准拖动时歌词快照立刻按新偏移重算，播放页/桌面歌词/推送
 * 全部跟随，不用切歌才生效。拖动中只改内存（[update] persist=false），
 * 松手再落盘，避免拖动事件率把磁盘写爆。
 */
@Singleton
class LyricCalibrationStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /** 内存缓存：最近读/写的那首（校准工具与播放的是同一首时零读盘） */
    @Volatile
    private var cachedKey: String? = null

    @Volatile
    private var cached: LyricCalibration = LyricCalibration()

    fun calibrationFor(songKey: String?): LyricCalibration {
        if (songKey == null) return LyricCalibration()
        if (songKey == cachedKey) return cached
        val loaded = LyricCalibration.decode(prefs.getString(songKey, null))
        cachedKey = songKey
        cached = loaded
        return loaded
    }

    /**
     * 更新某首歌的校准。identity（全零）直接删条目，不留垃圾键。
     * @param persist false = 拖动中的实时预览，只改内存+发 revision；
     *   松手时以 true 再调一次落盘。
     */
    fun update(songKey: String, calibration: LyricCalibration, persist: Boolean = true) {
        val normalized = calibration.normalized()
        cachedKey = songKey
        cached = normalized
        _revision.value += 1
        if (!persist) return
        if (normalized.isIdentity) {
            prefs.edit().remove(songKey).apply()
        } else {
            prefs.edit().putString(songKey, normalized.encode()).apply()
        }
    }

    fun clear(songKey: String) = update(songKey, LyricCalibration())

    /** 备份导出：每行 歌曲键\t校准编码；无校准返回空串 */
    fun exportText(): String = prefs.all.entries
        .mapNotNull { (key, value) ->
            val encoded = value as? String ?: return@mapNotNull null
            if (LyricCalibration.decode(encoded).isIdentity) {
                null
            } else {
                "$key\t$encoded"
            }
        }
        .sorted()
        .joinToString("\n")

    /**
     * 备份恢复：逐行验编码（解码为 identity 的脏行丢弃），
     * 整份替换现有校准；发 revision 让当前歌词立刻按新偏移重算。
     */
    fun importText(text: String) {
        val editor = prefs.edit().clear()
        text.lineSequence().forEach { line ->
            val parts = line.split('\t')
            if (parts.size < 2) return@forEach
            val calibration = LyricCalibration.decode(parts[1])
            if (!calibration.isIdentity) {
                editor.putString(
                    parts[0].take(128),
                    calibration.normalized().encode(),
                )
            }
        }
        editor.apply()
        cachedKey = null
        cached = LyricCalibration()
        _revision.value += 1
    }

    private companion object {
        const val PREFS_NAME = "yieyu_lyric_calibration"
    }
}
