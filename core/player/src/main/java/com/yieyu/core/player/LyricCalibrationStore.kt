package com.yieyu.core.player

import android.content.Context
import com.yieyu.core.domain.util.LyricCalibration
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 歌词校准的持久化（每首歌一份，键 = source|id 复合键）。 */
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

    fun calibrationFor(songKey: String?): LyricCalibration =
        songKey?.let { key ->
            key.takeIf { it == cachedKey }?.let { cached }
                ?: LyricCalibration.decode(prefs.getString(key, null)).also {
                    cachedKey = key
                    cached = it
                }
        } ?: LyricCalibration()

    /** 更新某首歌的校准。identity（全零）直接删条目，不留垃圾键。@param persist false
     * = 拖动中的实时预览，只改内存+发 revision；松手时以 true 再调一次落盘。 */
    fun update(songKey: String, calibration: LyricCalibration, persist: Boolean = true) {
        val normalized = calibration.normalized()
        cachedKey = songKey
        cached = normalized
        _revision.value += 1
        persist.takeIf { it }?.let {
            prefs.edit().apply {
                normalized.encode().takeUnless { normalized.isIdentity }
                    ?.let { putString(songKey, it) } ?: remove(songKey)
            }.apply()
        }
    }

    fun clear(songKey: String) = update(songKey, LyricCalibration())

    /** 备份导出：每行 歌曲键\t校准编码；无校准返回空串 */
    fun exportText(): String = prefs.all.entries
        .mapNotNull { (key, value) ->
            val encoded = value as? String ?: return@mapNotNull null
            "$key\t$encoded".takeUnless {
                LyricCalibration.decode(encoded).isIdentity
            }
        }
        .sorted()
        .joinToString("\n")

    /** 备份恢复：逐行验编码（解码为 identity 的脏行丢弃），整份替换现有校准；
     * 发 revision 让当前歌词立刻按新偏移重算。 */
    fun importText(text: String) {
        val editor = prefs.edit().clear()
        text.lineSequence()
            .map { it.split('\t') }
            .filter { it.size >= 2 }
            .forEach { parts ->
                LyricCalibration.decode(parts[1])
                    .takeUnless { it.isIdentity }
                    ?.let {
                        editor.putString(
                            parts[0].take(128),
                            it.normalized().encode(),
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
