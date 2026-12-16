package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.normalizeMusicId
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.TextScan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** 宿主与落雪脚本之间的协议翻译层（纯函数，可单测）。 */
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
        AudioQuality.FLAC_24BIT -> "flac24bit"
        AudioQuality.MASTER -> "master"
    }

    /** 音质词归一：只归一拼写变体（FLAC24 / 320 / atmos-plus），
     * hires/atmos/master 是脚本服务端真实存在的独立档位，压成 flac24bit 等于替脚本把拉流档位砍掉。 */
    fun normalizeQualityWord(word: String): String? =
        when (word.trim().lowercase().replace("-", "_").replace(" ", "")) {
            "128k", "128" -> "128k"
            "192k", "192" -> "192k"
            "320k", "320" -> "320k"
            "flac" -> "flac"
            "flac24bit", "flac24", "24bit" -> "flac24bit"
            "hires", "hi_res" -> "hires"
            "atmos" -> "atmos"
            "atmos_plus", "atmosplus" -> "atmos_plus"
            "master" -> "master"
            else -> null
        }

    /** 落雪音质词 → 客户端档位（回报实际音质时用） */
    fun qualityOf(word: String, fallback: AudioQuality): AudioQuality =
        when (normalizeQualityWord(word)) {
            "128k" -> AudioQuality.STANDARD
            "192k", "320k" -> AudioQuality.HIGH
            "flac" -> AudioQuality.FLAC
            "flac24bit", "hires" -> AudioQuality.FLAC_24BIT
            "atmos", "atmos_plus", "master" -> AudioQuality.MASTER
            else -> fallback
        }

    private val QUALITY_RANK = mapOf(
        "128k" to 0, "192k" to 1, "320k" to 2, "flac" to 3, "flac24bit" to 4,
        "hires" to 5, "atmos" to 6, "atmos_plus" to 7, "master" to 8,
    )

    /** 给某脚本的音质尝试梯子：从请求档往下，只试脚本声明过的档。 */
    fun qualityLadder(requested: AudioQuality, declared: List<String>): List<String> {
        val want = qualityWord(requested)
        // 声明词原样派发（大小写不改，服务端可能敏感），排序看归一后的档位；同档异写（320k/320）只留第一个，
        // 不重跑脚本。
        val known = declared
            .mapNotNull { word -> normalizeQualityWord(word)?.let { word to it } }
            .distinctBy { it.second }
        val unknown = declared
            .filter { normalizeQualityWord(it) == null }
            .distinct()
        known.takeIf { it.isEmpty() }?.let {
            return unknown.ifEmpty { listOf(want) }.take(MAX_LADDER_RUNGS)
        }
        val wantRank = QUALITY_RANK[want] ?: 2
        val usable = known
            .filter { (QUALITY_RANK[it.second] ?: -1) in 0..wantRank }
            .sortedByDescending { QUALITY_RANK[it.second] }
            .map { it.first }
        // 声明的档全比请求高（比如只要 flac24bit）：也给它一次机会用最低声明档，
        // 总比直接放弃强；实际音质按尝试的词回报，不冒充请求档。
        val ladder = usable.ifEmpty {
            listOf(
                known.minByOrNull { QUALITY_RANK[it.second] ?: Int.MAX_VALUE }?.first
                    ?: want,
            )
        }
        // 封顶三档（最高档→320k 档→最低档）：逐档全试是请求放大源头
        val full = ladder + unknown
        return listOfNotNull(
            full.firstOrNull(),
            full.firstOrNull {
                (QUALITY_RANK[normalizeQualityWord(it)] ?: Int.MAX_VALUE) <= 2
            },
            full.lastOrNull(),
        ).distinct().take(MAX_LADDER_RUNGS)
    }

    const val MAX_LADDER_RUNGS = 3

    /** 组 musicInfo：id 各形态字段都填归一 id 让脚本取它认的那个，platformAltId
     * 按平台落对字段名，混填会让脚本拿错形态去请求。 */
    fun musicInfoJson(song: Song, code: String): JsonObject {
        val id = song.source.normalizeMusicId(song.id)
        return buildJsonObject {
            put("name", song.title)
            put("singer", song.artist)
            put("albumName", song.album.orEmpty())
            put("albumId", song.albumId.orEmpty())
            song.albumId?.takeIf { it.isNotBlank() }?.let { albumId ->
                put("album_id", albumId)
                // QQ 的专辑 id 本就是 albumMid 形态，脚本按这个名字取
                code.takeIf { it == "tx" }?.let { put("albumMid", albumId) }
            }
            song.artistId?.takeIf { it.isNotBlank() }?.let { artistId ->
                put("artistId", artistId)
                put("singerId", artistId)
            }
            put("source", code)
            put("interval", formatInterval(song.durationMs))
            put("img", song.coverUrl.orEmpty())
            // 老落雪宿主 toOldMusicInfo 的字段形态：脚本可能读 types/_types/typeUrl，
            // 缺字段会让脚本判无此档/抛错。原生无逐歌音质元数据，给空形态不冒充。
            put("types", JsonArray(emptyList()))
            putJsonObject("_types") {}
            putJsonObject("typeUrl") {}
            code.takeIf { it == "tx" }?.let { put("strMediaMid", id) }
            put("id", id)
            put(SensitiveStrings.qqSongmidField, id)
            put("hash", id)
            put("copyrightId", id)
            put("songId", id)
            song.platformAltId?.takeIf { it.isNotBlank() }?.let { alt ->
                when (code) {
                    "tx" -> put("songId", alt)
                    "kg" -> {
                        put("albumAudioId", alt)
                        put(SensitiveStrings.kugouAlbumAudioIdField, alt)
                    }
                    else -> put("albumAudioId", alt)
                }
            }
        }
    }

    /** 时长毫秒 → 落雪的 mm:ss 字符串 */
    fun formatInterval(durationMs: Long): String =
        durationMs.takeIf { it > 0 }?.let {
            val totalSeconds = it / 1000
            "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
        }.orEmpty()

    /** 一次动作派发的请求信封（宿主 → 脚本 handler）。 */
    fun requestEnvelopeJson(
        song: Song,
        code: String,
        qualityWord: String,
        action: String = "musicUrl",
    ): String =
        buildJsonObject {
            put("action", action)
            put("source", code)
            putJsonObject("info") {
                put("type", qualityWord)
                put("musicInfo", musicInfoJson(song, code))
                action.takeUnless { it == "musicUrl" }?.let {
                    musicInfoJson(song, code).forEach { (key, value) ->
                        put(key, value)
                    }
                }
            }
        }.toString()

    // inited 声明来自不可信脚本：条目数与字段长度都封顶，防一份声明把索引文件撑爆；
    // 同一平台码大小写两种写法只保留一份（优先能出 musicUrl 的那份），免得解析层 firstOrNull 挑中没动作的那份。
    private const val MAX_DECLARED_SOURCES = 32
    private const val MAX_DECLARED_LIST = 16

    /** 解析 inited 声明；结构不对返回空表（调用方据此判定脚本不合格） */
    fun parseDeclaredSources(inited: JsonObject?): List<DeclaredSource> {
        val sources = inited?.get("sources") as? JsonObject ?: return emptyList()
        val byCode = LinkedHashMap<String, DeclaredSource>()
        for ((rawCode, value) in sources.entries.take(MAX_DECLARED_SOURCES)) {
            val obj = value as? JsonObject ?: continue
            val code = rawCode.trim().lowercase().take(16)
                .takeIf { it.isNotBlank() } ?: continue
            val declared = DeclaredSource(
                code = code,
                name = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(128),
                actions = stringList(obj["actions"]).map { canonicalAction(it) }.distinct(),
                // 落雪拼写是 qualitys；少数脚本写 qualities，两个都认，qualitys 优先声明词原样保留（只去空白、
                // 不改大小写）：派发时用脚本自己的词，归一只用于梯子排序，服务端认的是声明词本身
                qualitys = stringList(obj["qualitys"]).ifEmpty { stringList(obj["qualities"]) }
                    .map { it.trim() }
                    .distinct(),
            )
            val existing = byCode[code]
            (existing == null ||
                (!existing.supportsMusicUrl && declared.supportsMusicUrl))
                .takeIf { it }?.let { byCode[code] = declared }
        }
        return byCode.values.toList()
    }

    /** 动作名归一：'musicurl' / 'MusicUrl' 这类写法不该让脚本被判无能力 */
    private fun canonicalAction(action: String): String =
        when (action.trim().lowercase()) {
            "musicurl" -> "musicUrl"
            "lyric" -> "lyric"
            "pic" -> "pic"
            else -> action.trim()
        }

    private fun stringList(value: kotlinx.serialization.json.JsonElement?): List<String> =
        (value as? JsonArray)?.take(MAX_DECLARED_LIST)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.take(64) }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    private const val MAX_PLAY_URL_CHARS = 16 * 1024

    /**
     * 直链拆 (authority, path)：http/https 协议（大小写不敏感）后
     * authority 至少一字且不含 /?#，path 止于 ? 或 #。形态不成立 null。
     * 入参已在调用方拦过空白/控制字符，fragment 段不另查行终止符。
     */
    private fun playUrlParts(url: String): Pair<String, String>? {
        val authorityStart = when {
            TextScan.startsWithIgnoreCase(url, 0, "https://") -> 8
            TextScan.startsWithIgnoreCase(url, 0, "http://") -> 7
            else -> return null
        }
        val authorityEnd = TextScan.runEnd(url, authorityStart) { it !in "/?#" }
        authorityEnd.takeIf { it == authorityStart }?.let { return null }
        val pathEnd = TextScan.runEnd(url, authorityEnd) { it != '?' && it != '#' }
        return url.substring(authorityStart, authorityEnd) to
            url.substring(authorityEnd, pathEnd)
    }

    /** 校验脚本交回的直链：只认带 host 的 http/https、无 userinfo、
     * 不是解析服务常见的错误占位音频。 */
    fun validatePlayUrl(raw: String?): String {
        val url = raw?.trim().orEmpty()
        url.takeIf { it.isEmpty() }?.let {
            throw CustomSourceException("自定义源没有返回播放地址")
        }
        url.length.takeIf { it > MAX_PLAY_URL_CHARS }?.let {
            throw CustomSourceException("自定义源返回的播放地址过长，已拒绝")
        }
        url.takeIf { it.any { ch -> ch.isWhitespace() || ch.isISOControl() } }
            ?.let { throw CustomSourceException("自定义源返回的播放地址不合法") }
        val (authority, path) = playUrlParts(url)
            ?: throw CustomSourceException("自定义源返回的不是 http/https 直链，已拒绝")
        authority.takeIf { '@' in it }?.let {
            throw CustomSourceException("自定义源返回的不是 http/https 直链，已拒绝")
        }
        // 反斜杠在 authority/path 里会被部分解析器当斜杠读，形态歧义直接拒
        (authority to path).takeIf { '\\' in it.first || '\\' in it.second }
            ?.let { throw CustomSourceException("自定义源返回的播放地址不合法") }
        val host = parseAuthorityHost(authority)
            ?: throw CustomSourceException("自定义源返回的不是 http/https 直链，已拒绝")
        host.takeIf { it.isBlank() }?.let {
            throw CustomSourceException("自定义源返回的不是 http/https 直链，已拒绝")
        }
        url.takeIf { TextScan.containsErrorPlaceholderMp3(it) }?.let {
            throw CustomSourceException("自定义源返回的是错误占位音频")
        }
        return url
    }


    /** 脚本交回的地址解析：本地网关形态的脚本常交回相对代理路径（/api/v1/file/...），
     * 与网关通道同一口径——按脚本自己最后一次请求的基准解析成绝对地址再过 [validatePlayUrl]。 */
    fun resolveReturnedUrl(raw: String?, baseUrl: String?): String {
        val url = raw?.trim().orEmpty()
        url.takeIf { it.isEmpty() }?.let {
            throw CustomSourceException("自定义源没有返回播放地址")
        }
        url.takeIf {
            it.any { ch -> ch.isWhitespace() || ch.isISOControl() } || '\\' in it
        }?.let { throw CustomSourceException("自定义源返回的播放地址不合法") }
        val absolute = when {
            url.startsWith("http://", ignoreCase = true) ||
                url.startsWith("https://", ignoreCase = true) -> url
            baseUrl.isNullOrBlank() -> url
            else -> runCatching {
                java.net.URI(baseUrl).resolve(url).toString()
            }.getOrDefault(url)
        }
        return validatePlayUrl(absolute)
    }

    /** 脚本 musicUrl 交回的完整结果（宿主拆字段后的形态） */
    data class ScriptPlayResult(
        val url: String,
        /** 原样 ekey（不规范化/不解析）；类型不对时为 null */
        val ekey: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val expiresAtMs: Long? = null,
    ) {
        /** 是否按加密链处理：与网关 hasEkey 同口径（非空且不是字符串 "null"）。只决定排序兜底，
         * 带 ekey 不提权。 */
        val encrypted: Boolean
            get() = ekey?.trim().let { !it.isNullOrEmpty() && !it.equals("null", true) }
    }

    /** 拆脚本 musicUrl 结果：只强制 url 合法，ekey/headers/expires_in 逐字段容错；
     * 整份拒绝会让脚本明明出链却无声（旧白名单根因），绝不整份拒绝。 */
    fun parseScriptPlayResult(raw: String, nowMs: Long): ScriptPlayResult {
        val text = raw.trim()
        val obj = text.takeIf { it.startsWith("{") }?.let {
            runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        return when {
            obj != null -> ScriptPlayResult(
                url = obj.stringField("url")?.takeIf { it.isNotBlank() }
                    ?: throw CustomSourceException("自定义源没有返回播放地址"),
                ekey = listOf(SensitiveStrings.ekeyField, SensitiveStrings.qqQmc2EkeyField)
                    .firstNotNullOfOrNull { obj.stringField(it) },
                headers = SandboxHttpPolicy.sanitizeReturnedHeaders(
                    (obj["headers"] as? JsonObject)?.entries
                        ?.mapNotNull { (name, value) ->
                            (value as? JsonPrimitive)?.takeIf { it.isString }
                                ?.let { name to it.content }
                        }
                        ?.toMap()
                        .orEmpty(),
                ),
                expiresAtMs = obj.expiresAtMs(nowMs),
            )
            text.isNotEmpty() && !text.startsWith("{") ->
                ScriptPlayResult(url = text)
            else -> throw CustomSourceException("自定义源没有返回播放地址")
        }
    }

    /** 字符串字段原样取：只认 JSON 字符串类型，内容一字不改 */
    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** expires_in（数字秒）→ 绝对过期时刻；类型错/非正忽略，封顶 30 天防溢出 */
    private fun JsonObject.expiresAtMs(nowMs: Long): Long? =
        (this["expires_in"] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.content?.toDoubleOrNull()
            ?.takeIf { it > 0.0 }
            ?.let { nowMs + (it.coerceAtMost(MAX_EXPIRES_IN_SECONDS) * 1000).toLong() }

    private const val MAX_EXPIRES_IN_SECONDS = 30.0 * 24 * 3600

    /** authority → host；端口存在时必须合法，IPv6 必须带方括号且闭合 */
    private fun parseAuthorityHost(authority: String): String? =
        authority.takeIf { it.startsWith("[") }?.let {
            val close = it.indexOf(']')
            close.takeIf { index -> index <= 1 }?.let { return null }
            val rest = it.substring(close + 1)
            rest.takeIf { suffix ->
                suffix.isNotEmpty() && !isValidPortSuffix(suffix)
            }?.let { return null }
            it.substring(1, close)
        } ?: run {
            val colon = authority.lastIndexOf(':')
            colon.takeIf { it >= 0 }?.let { index ->
                authority.substring(index).takeUnless { isValidPortSuffix(it) }
                    ?.let { return null }
                authority.substring(0, index)
            } ?: authority
        }

    private fun isValidPortSuffix(suffix: String): Boolean =
        suffix.takeIf { it.startsWith(":") && it.length > 1 }
            ?.substring(1)?.toIntOrNull()
            ?.let { it in 1..65535 } ?: false
}
