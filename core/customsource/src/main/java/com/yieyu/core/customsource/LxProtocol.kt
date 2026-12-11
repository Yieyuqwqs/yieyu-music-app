package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.normalizeMusicId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 宿主与落雪脚本之间的协议翻译层（纯函数，可单测）。
 *
 * 脚本侧的公开约定：
 * - 顶层调 `lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { name, type: 'music',
 *   actions: ['musicUrl'], qualitys: ['128k', ...] }, ... } })` 声明能力
 * - `lx.on(lx.EVENT_NAMES.request, handler)` 收 `{ action, source, info }`，
 *   musicUrl 时 info = `{ type: 音质词, musicInfo: {...} }`，handler 返回
 *   Promise<string>（直链）或直接返回字符串
 * - 平台码 wy/tx/kg/kw/mg，音质词 128k/320k/flac/flac24bit
 *
 * 本层只接 musicUrl：lyric/pic 声明会被记录但不调用（歌词/封面走客户端
 * 直连，见 core:network），不假装支持。
 */
object LxProtocol {

    /** 客户端平台 → 落雪平台码；没有对应码的平台返回 null（脚本帮不上忙） */
    fun codeOf(platform: MusicPlatform): String? = when (platform) {
        MusicPlatform.NETEASE -> "wy"
        MusicPlatform.QQ -> "tx"
        MusicPlatform.KUGOU -> "kg"
        MusicPlatform.KUWO -> "kw"
        else -> null
    }

    /** 客户端音质档 → 落雪音质词 */
    fun qualityWord(quality: AudioQuality): String = when (quality) {
        AudioQuality.STANDARD -> "128k"
        AudioQuality.HIGH -> "320k"
        AudioQuality.FLAC -> "flac"
        AudioQuality.FLAC_24BIT, AudioQuality.MASTER -> "flac24bit"
    }

    /** 落雪音质词 → 客户端档位（回报实际音质时用） */
    fun qualityOf(word: String, fallback: AudioQuality): AudioQuality = when (word.trim().lowercase()) {
        "128k" -> AudioQuality.STANDARD
        "192k", "320k" -> AudioQuality.HIGH
        "flac" -> AudioQuality.FLAC
        "flac24bit" -> AudioQuality.FLAC_24BIT
        else -> fallback
    }

    private val QUALITY_RANK = mapOf("128k" to 0, "192k" to 1, "320k" to 2, "flac" to 3, "flac24bit" to 4)

    /**
     * 给某脚本的音质尝试梯子：从请求档往下，只试脚本声明过的档。
     * 脚本没声明 qualitys 时按请求档试一次（老脚本常见，失败再由上层换脚本）。
     */
    fun qualityLadder(requested: AudioQuality, declared: List<String>): List<String> {
        val want = qualityWord(requested)
        if (declared.isEmpty()) return listOf(want)
        val wantRank = QUALITY_RANK[want] ?: 2
        val usable = declared.map { it.trim().lowercase() }
            .filter { (QUALITY_RANK[it] ?: -1) in 0..wantRank }
            .distinct()
            .sortedByDescending { QUALITY_RANK[it] }
        // 声明的档全比请求高（比如只要 flac24bit）：也给它一次机会用最低声明档，
        // 总比直接放弃强；实际音质按尝试的词回报，不冒充请求档。
        return usable.ifEmpty {
            listOfNotNull(declared.map { it.trim().lowercase() }
                .filter { it in QUALITY_RANK }
                .minByOrNull { QUALITY_RANK[it] ?: Int.MAX_VALUE })
        }
    }

    /**
     * 组 musicInfo。字段名按落雪公开格式给全：各平台 id 形态不同，
     * songmid/hash/copyrightId 都填同一归一 id，脚本取它认的那个；
     * name/singer/albumName/img/interval 有就给，脚本的按名兜底线靠它们。
     */
    fun musicInfoJson(song: Song, code: String): JsonObject {
        val id = song.source.normalizeMusicId(song.id)
        return buildJsonObject {
            put("name", song.title)
            put("singer", song.artist)
            put("albumName", song.album.orEmpty())
            put("albumId", song.albumId.orEmpty())
            put("source", code)
            put("interval", formatInterval(song.durationMs))
            put("img", song.coverUrl.orEmpty())
            put("songmid", id)
            put("hash", id)
            put("copyrightId", id)
            put("songId", id)
            song.platformAltId?.let { put("albumAudioId", it) }
        }
    }

    /** 时长毫秒 → 落雪的 mm:ss 字符串 */
    fun formatInterval(durationMs: Long): String {
        if (durationMs <= 0) return ""
        val totalSeconds = durationMs / 1000
        return "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }

    /** 一次 musicUrl 派发的请求信封（宿主 → 脚本 handler） */
    fun requestEnvelopeJson(song: Song, code: String, qualityWord: String): String =
        buildJsonObject {
            put("action", "musicUrl")
            put("source", code)
            putJsonObject("info") {
                put("type", qualityWord)
                put("musicInfo", musicInfoJson(song, code))
            }
        }.toString()

    /** 解析 inited 声明；结构不对返回空表（调用方据此判定脚本不合格） */
    fun parseDeclaredSources(inited: JsonObject?): List<DeclaredSource> {
        val sources = inited?.get("sources") as? JsonObject ?: return emptyList()
        return sources.entries.mapNotNull { (code, value) ->
            val obj = value as? JsonObject ?: return@mapNotNull null
            DeclaredSource(
                code = code.trim().lowercase(),
                name = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                actions = stringList(obj["actions"]),
                // 落雪拼写是 qualitys；少数脚本写 qualities，两个都认，qualitys 优先
                qualitys = stringList(obj["qualitys"]).ifEmpty { stringList(obj["qualities"]) },
            )
        }.filter { it.code.isNotBlank() }
    }

    private fun stringList(value: kotlinx.serialization.json.JsonElement?): List<String> =
        (value as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    /**
     * 校验脚本交回的直链：只认带 host 的 http/https、无 userinfo、
     * 不是解析服务常见的错误占位音频。脚本返回什么都不能直达播放器，
     * 这一关与网关直链同一标准（core:network 的 SourceProtocol）。
     */
    fun validatePlayUrl(raw: String?): String {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty()) throw CustomSourceException("自定义源没有返回播放地址")
        if (url.any { it.isWhitespace() || it.isISOControl() }) {
            throw CustomSourceException("自定义源返回的播放地址不合法")
        }
        val uri = runCatching { java.net.URI(url) }.getOrNull()
            ?: throw CustomSourceException("自定义源返回的播放地址不合法")
        val scheme = uri.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank() || uri.userInfo != null) {
            throw CustomSourceException("自定义源返回的不是 http/https 直链，已拒绝")
        }
        if (Regex("""/er{1,2}or\.mp3""", RegexOption.IGNORE_CASE).containsMatchIn(url)) {
            throw CustomSourceException("自定义源返回的是错误占位音频")
        }
        return url
    }
}
