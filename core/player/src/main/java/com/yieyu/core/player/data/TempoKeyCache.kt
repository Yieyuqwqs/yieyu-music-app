package com.yieyu.core.player.data

import com.yieyu.core.domain.util.asBit

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.yieyu.core.domain.model.SongAudioFeatures
import kotlinx.coroutines.flow.first

private val Context.tempoKeyStore by preferencesDataStore(name = "tempo_key_cache")

/** BPM/调性分析结果缓存：按歌曲复合键（平台|id，与播放器 keyOf 同形）存 [SongAudioFeatures]，
 * 命中就不再累积分析（只留节拍脉冲），歌曲信息打开即有数。 */
class TempoKeyCache(context: Context) {

    private val appContext = context.applicationContext

    /** 内存镜像（LRU 顺序）；load 前为空，播放器据此判断命中 */
    private val entries = LinkedHashMap<String, SongAudioFeatures>()

    @Volatile
    var loaded: Boolean = false
        private set

    suspend fun load() {
        // 取消不能当读失败吞掉：吞了会把空表当已加载、清掉内存镜像
        val raw = try {
            appContext.tempoKeyStore.data.first()[KEY_ENTRIES]
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        synchronized(entries) {
            entries.clear()
            entries.putAll(TempoKeyCacheCodec.decode(raw))
        }
        loaded = true
    }

    /** 全部条目快照（情绪电台组单用；不刷新 LRU 顺序） */
    fun snapshot(): Map<String, SongAudioFeatures> = synchronized(entries) {
        LinkedHashMap(entries)
    }

    /** 命中返回特征并刷新 LRU 顺序；未命中 null */
    fun get(songKey: String): SongAudioFeatures? = synchronized(entries) {
        val hit = entries.remove(songKey) ?: return null
        entries[songKey] = hit
        hit
    }

    /** 写入一条（不可信的结果直接拒绝，返回 false）。已有条目只在新结果分析更久时覆盖——长分析比短分析可信。
     * 落盘由调用方在协程里 [persist]，这里只动内存。 */
    fun put(songKey: String, features: SongAudioFeatures): Boolean {
        features.takeIf { TempoKeyCacheCodec.isCacheable(it) } ?: return false
        synchronized(entries) {
            entries[songKey]?.takeIf {
                it.analyzedSeconds >= features.analyzedSeconds
            }?.let { return false }
            entries.remove(songKey)
            entries[songKey] = features
            while (entries.size > TempoKeyCacheCodec.MAX_ENTRIES) {
                entries.remove(entries.keys.first())
            }
        }
        return true
    }

    suspend fun persist() {
        val raw = synchronized(entries) {
            TempoKeyCacheCodec.encode(entries)
        }
        runCatching {
            appContext.tempoKeyStore.edit { prefs -> prefs[KEY_ENTRIES] = raw }
        }
    }

    private companion object {
        val KEY_ENTRIES = stringPreferencesKey("entries")
    }
}

/** 缓存编解码（纯函数，单测覆盖）：一行一首，字段以 | 分隔。 */
object TempoKeyCacheCodec {

    const val MAX_ENTRIES = 500

    /** 落盘门槛：分析够久，且 BPM/调性至少一个置信过线 */
    fun isCacheable(features: SongAudioFeatures): Boolean =
        features.algorithmVersion ==
            SongAudioFeatures.CURRENT_ALGORITHM_VERSION &&
            features.analyzedSeconds >= MIN_CACHE_SECONDS &&
            ((features.hasBpm &&
                features.bpmConfidence >= MIN_CACHE_CONFIDENCE) ||
                (features.hasKey &&
                    features.keyConfidence >= MIN_CACHE_CONFIDENCE))

    private const val MIN_CACHE_SECONDS = 20f
    private const val MIN_CACHE_CONFIDENCE = 0.45f

    /** 行格式：songKey|bpm|bpmConf|keyPc|keyMinor|keyConf|energy|
     * seconds|version songKey 本身含一个 |（平台|id），故从右往左切固定 8 个字段。 */
    fun encode(entries: Map<String, SongAudioFeatures>): String =
        entries.entries.joinToString("\n") { (key, f) ->
            listOf(
                key,
                f.bpm?.let { format(it) } ?: "",
                format(f.bpmConfidence),
                f.keyPc?.toString() ?: "",
                f.keyMinor.asBit().toString(),
                format(f.keyConfidence),
                format(f.energy),
                format(f.analyzedSeconds),
                f.algorithmVersion.toString(),
            ).joinToString("|")
        }

    fun decode(raw: String?): LinkedHashMap<String, SongAudioFeatures> {
        val out = LinkedHashMap<String, SongAudioFeatures>()
        raw?.takeUnless { it.isBlank() }?.lineSequence()
            ?.filter { it.isNotBlank() }
            ?.map { it.split("|") }
            // songKey 至少含平台|id 两段 + 8 个特征字段
            ?.filter { it.size >= 10 }
            ?.forEach { parts ->
            val fields = parts.takeLast(8)
            val songKey = parts.dropLast(8).joinToString("|")
            val version = fields[7].toIntOrNull()
                ?.takeIf { it == SongAudioFeatures.CURRENT_ALGORITHM_VERSION }
                ?: return@forEach
            val bpm = fields[0].toFloatOrNull()?.takeIf { it > 0f && it.isFinite() }
            val keyPc = fields[2].toIntOrNull()?.takeIf { it in 0..11 }
            listOfNotNull(bpm, keyPc).takeIf { it.isNotEmpty() }
                ?: return@forEach
            out[songKey] = SongAudioFeatures(
                bpm = bpm,
                bpmConfidence = fields[1].toFloatOrNull()
                    ?.coerceIn(0f, 1f) ?: 0f,
                keyPc = keyPc,
                keyMinor = fields[3] == "1",
                keyConfidence = fields[4].toFloatOrNull()
                    ?.coerceIn(0f, 1f) ?: 0f,
                energy = fields[5].toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f,
                analyzedSeconds = fields[6].toFloatOrNull()
                    ?.coerceAtLeast(0f) ?: 0f,
                algorithmVersion = version,
            )
            while (out.size > MAX_ENTRIES) out.remove(out.keys.first())
        }
        return out
    }

    private fun format(value: Float): String =
        String.format(java.util.Locale.US, "%.3f", value)
}
