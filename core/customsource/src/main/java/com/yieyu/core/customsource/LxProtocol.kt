package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.EncryptionInfo
import com.yieyu.core.domain.model.EncryptionScheme
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.normalizeMusicId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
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
 * - 平台码 wy/tx/kg/kw/mg，音质词 128k/320k/flac/flac24bit/hires/
 *   atmos/atmos_plus/master（脚本声明什么词就原样用什么词派发，
 *   不压扁、不替脚本降档——它自己的服务端认它声明的词）
 *
 * musicUrl/lyric/pic 三个动作都接：歌词走脚本兜底（本平台无词时），
 * 封面同理。安全边界不在动作面收紧，在网络面：脚本只能经沙箱
 * 发受限 http/https 请求，交回的地址过形态校验+元数据封禁。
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
        AudioQuality.FLAC_24BIT -> "flac24bit"
        AudioQuality.MASTER -> "master"
    }

    /**
     * 音质词归一：只归一拼写变体（FLAC24 / 320 / atmos-plus），
     * hires/atmos/master 是脚本服务端真实存在的独立档位，
     * 压成 flac24bit 等于替脚本把拉流档位砍掉。认不出的返回 null。
     */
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

    /**
     * 给某脚本的音质尝试梯子：从请求档往下，只试脚本声明过的档。
     * 脚本没声明 qualitys 时按请求档试一次（老脚本常见，失败再由上层换脚本）；
     * 声明了但全是认不出的词时同样按请求档试一次——以前这种声明会得到
     * 空梯子，解析层一次都不试就报笼统失败。
     */
    fun qualityLadder(requested: AudioQuality, declared: List<String>): List<String> {
        val want = qualityWord(requested)
        // 声明词原样派发（大小写不改，服务端可能敏感），排序看归一
        // 后的档位；同档异写（320k/320）只留第一个，不重跑脚本。
        // 认不出的词排在已知梯子之后也试：脚本声明 jymaster/sky
        // 这类自有词时，派发宿主造的词永远对不上它自己的服务端。
        val known = declared
            .mapNotNull { word -> normalizeQualityWord(word)?.let { word to it } }
            .distinctBy { it.second }
        val unknown = declared
            .filter { normalizeQualityWord(it) == null }
            .distinct()
        if (known.isEmpty()) return unknown.ifEmpty { listOf(want) }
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
        return ladder + unknown
    }

    /**
     * 组 musicInfo。字段名按落雪公开格式给全：各平台 id 形态不同，
     * songmid/hash/copyrightId 都填同一归一 id，脚本取它认的那个；
     * name/singer/albumName/img/interval 有就给，脚本的按名兜底线靠它们。
     * 第二种 id 形态（platformAltId）按平台落到脚本认的字段名上：
     * QQ 是数字 songid、酷狗是 album_audio_id，混填会让脚本拿错形态去请求。
     */
    fun musicInfoJson(song: Song, code: String): JsonObject {
        val id = song.source.normalizeMusicId(song.id)
        return buildJsonObject {
            put("name", song.title)
            put("singer", song.artist)
            put("albumName", song.album.orEmpty())
            put("albumId", song.albumId.orEmpty())
            if (!song.albumId.isNullOrBlank()) {
                put("album_id", song.albumId)
                // QQ 的专辑 id 本就是 albumMid 形态，脚本按这个名字取
                if (code == "tx") put("albumMid", song.albumId)
            }
            song.artistId?.takeIf { it.isNotBlank() }?.let { artistId ->
                put("artistId", artistId)
                put("singerId", artistId)
            }
            put("source", code)
            put("interval", formatInterval(song.durationMs))
            put("img", song.coverUrl.orEmpty())
            put("id", id)
            put("songmid", id)
            put("hash", id)
            put("copyrightId", id)
            put("songId", id)
            song.platformAltId?.takeIf { it.isNotBlank() }?.let { alt ->
                when (code) {
                    "tx" -> put("songId", alt)
                    "kg" -> {
                        put("albumAudioId", alt)
                        put("album_audio_id", alt)
                    }
                    else -> put("albumAudioId", alt)
                }
            }
        }
    }

    /** 时长毫秒 → 落雪的 mm:ss 字符串 */
    fun formatInterval(durationMs: Long): String {
        if (durationMs <= 0) return ""
        val totalSeconds = durationMs / 1000
        return "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }

    /**
     * 一次动作派发的请求信封（宿主 → 脚本 handler）。
     * musicUrl 的 info = {type, musicInfo}；lyric/pic 按落雪约定
     * info 就是 musicInfo 本身——两种读法都给：字段平铺在 info 上、
     * 同时嵌一份 musicInfo，handler 取 info.songmid 或
     * info.musicInfo.songmid 都能拿到，不因信封形态对不上取不到词。
     */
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
                if (action != "musicUrl") {
                    musicInfoJson(song, code).forEach { (key, value) ->
                        put(key, value)
                    }
                }
            }
        }.toString()

    // inited 声明来自不可信脚本：条目数与字段长度都封顶，防一份声明把
    // 索引文件撑爆；同一平台码大小写两种写法只保留一份（优先能出
    // musicUrl 的那份），免得解析层 firstOrNull 挑中没动作的那份。
    private const val MAX_DECLARED_SOURCES = 32
    private const val MAX_DECLARED_LIST = 16

    /** 解析 inited 声明；结构不对返回空表（调用方据此判定脚本不合格） */
    fun parseDeclaredSources(inited: JsonObject?): List<DeclaredSource> {
        val sources = inited?.get("sources") as? JsonObject ?: return emptyList()
        val byCode = LinkedHashMap<String, DeclaredSource>()
        for ((rawCode, value) in sources.entries.take(MAX_DECLARED_SOURCES)) {
            val obj = value as? JsonObject ?: continue
            val code = rawCode.trim().lowercase().take(16)
            if (code.isBlank()) continue
            val declared = DeclaredSource(
                code = code,
                name = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(128),
                actions = stringList(obj["actions"]).map { canonicalAction(it) }.distinct(),
                // 落雪拼写是 qualitys；少数脚本写 qualities，两个都认，qualitys 优先
                // 声明词原样保留（只去空白、不改大小写）：派发时用脚本
                // 自己的词，归一只用于梯子排序，服务端认的是声明词本身
                qualitys = stringList(obj["qualitys"]).ifEmpty { stringList(obj["qualities"]) }
                    .map { it.trim() }
                    .distinct(),
            )
            val existing = byCode[code]
            if (existing == null || (!existing.supportsMusicUrl && declared.supportsMusicUrl)) {
                byCode[code] = declared
            }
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

    /** updateAlert 的 updateUrl 上限：展示文案不是数据通道 */
    private const val MAX_UPDATE_URL_CHARS = 2_048

    /**
     * updateAlert 的 updateUrl 校验：只认带 host 的 http/https、
     * 无 userinfo、无空白/控制符/反斜杠、长度封顶。不合格返回空串
     * （只丢链接、保留 log 文案）：链接是给用户看的，javascript:/
     * file:/钓鱼式 userinfo 形态绝不进展示层，更不自动打开。
     */
    fun sanitizeUpdateUrl(raw: String?): String {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty() || url.length > MAX_UPDATE_URL_CHARS) return ""
        if (url.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return ""
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return ""
        val scheme = url.substring(0, schemeEnd).lowercase()
        if (scheme != "http" && scheme != "https") return ""
        val authority = url.substring(schemeEnd + 3)
            .substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isBlank() || '@' in authority) return ""
        val host = parseAuthorityHost(authority) ?: return ""
        return if (host.isBlank()) "" else url
    }

    /**
     * 脚本 musicUrl 结果（白名单归一后）：直链 + 加密标记/信息/有效期。
     * 与 [com.yieyu.core.domain.model.PlayUrl] 同构：[encrypted] 与
     * [encryption] 分开表达——非空坏 ekey 时 encrypted=true、
     * encryption=null（对齐网关 IKUN 口径），走加密兜底不截停明文。
     */
    data class ScriptMusicUrl(
        val url: String,
        val encrypted: Boolean = false,
        val encryption: EncryptionInfo? = null,
        val expiresInSec: Long? = null,
    ) {
        init {
            require(encryption == null || encrypted) {
                "有 EncryptionInfo 时 encrypted 必须为 true"
            }
        }
    }

    /** expires_in 上限（秒）：直链寿命以分钟计，30 天已是宽容封顶 */
    private const val MAX_EXPIRES_IN_SEC = 30L * 24 * 3600

    /**
     * 解析脚本 musicUrl 结果，两种形态：
     * - 纯字符串：直链本身（老脚本兼容，恒明文口径）；
     * - 对象：白名单只取 {url, qmc2_ekey, expires_in}，其余字段
     *   一律不透传（脚本塞的 cookie/headers 进不了播放链）。
     *
     * 归一单点（[normalizeEkey] / [normalizeExpiresIn]），只有
     * 「没有合法 url」才整份拒绝：附属字段形态再怪也不让 url
     * 陪葬（7f5375e 白名单整份拒绝回归：脚本回
     * {url, qmc2_ekey:''} / {url, expires_in:'3600'} 能解析
     * 放不出来）。字段 JSON 类型仍是契约的一部分：先判类型再取
     * 内容，contentOrNull 会把数字/布尔字符串化（123 → "123"，
     * 恰好全是 Base64 字符集），只看内容会让 qmc2_ekey:123
     * 冒充合法密钥——它归一为 encrypted=true、encryption=null。
     */
    fun parseMusicUrlResult(raw: String): ScriptMusicUrl {
        val text = raw.trim()
        return when {
            !text.startsWith("{") -> ScriptMusicUrl(url = text)
            else -> parseMusicUrlObject(text)
        }
    }

    private fun parseMusicUrlObject(text: String): ScriptMusicUrl {
        val obj = runCatching {
            Json.parseToJsonElement(text) as? JsonObject
        }.getOrNull() ?: throw CustomSourceException("自定义源返回的结果不是合法对象")
        val url = obj.stringField("url")
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw CustomSourceException("自定义源返回的对象里没有 url 直链")
        val (encrypted, encryption) = normalizeEkey(obj["qmc2_ekey"])
        return ScriptMusicUrl(
            url = url,
            encrypted = encrypted,
            encryption = encryption,
            expiresInSec = normalizeExpiresIn(obj["expires_in"]),
        )
    }

    /**
     * ekey 归一：缺席等价形态（字段缺席 / null / false / 空串 /
     * 字符串 "null"，与网关 hasEkey 同口径）→ 明文；形态合法的
     * 字符串 → encrypted + [EncryptionInfo]；其余非空形态
     * （坏 Base64、超长、数字/true/对象/数组）→ encrypted=true、
     * encryption=null，url 保留走加密兜底，不拒绝不降明文。
     */
    private fun normalizeEkey(
        field: kotlinx.serialization.json.JsonElement?,
    ): Pair<Boolean, EncryptionInfo?> {
        val primitive = field as? JsonPrimitive
        val absent = when {
            field == null -> true
            field is kotlinx.serialization.json.JsonNull -> true
            primitive?.isString == true ->
                primitive.content.trim().let {
                    it.isEmpty() || it.equals("null", ignoreCase = true)
                }
            primitive?.contentOrNull == "false" -> true
            else -> false
        }
        val encryption = EncryptionInfo.create(
            EncryptionScheme.QMC2,
            primitive?.takeIf { it.isString }?.contentOrNull,
        )
        return (!absent) to encryption
    }

    /**
     * expires_in 归一：数字或字符串数字（'3600'）且在
     * 1..30 天内 → 秒数；其余（0/负数/null/false/'soon'/超限/
     * 小数/对象）只丢字段返回 null，永不整份拒绝。
     */
    private fun normalizeExpiresIn(
        field: kotlinx.serialization.json.JsonElement?,
    ): Long? {
        val primitive = field as? JsonPrimitive
        val seconds = when {
            primitive == null -> null
            primitive.isString -> primitive.content.trim().toLongOrNull()
            else -> primitive.longOrNull
        }
        return seconds?.takeIf { it in 1..MAX_EXPIRES_IN_SEC }
    }

    /** 白名单字符串字段：非 JSON 字符串（数字/布尔/null/对象）一律当没有 */
    private fun JsonObject.stringField(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private val PLAY_URL = Regex("""^(https?)://([^/?#]+)([^?#]*)(\?[^#]*)?(#.*)?$""", RegexOption.IGNORE_CASE)
    private const val MAX_PLAY_URL_CHARS = 16 * 1024

    /**
     * 校验脚本交回的直链：只认带 host 的 http/https、无 userinfo、
     * 不是解析服务常见的错误占位音频。脚本返回什么都不能直达播放器，
     * 这一关与网关直链同一标准（core:network 的 SourceProtocol）。
     *
     * 不用 java.net.URI 的 host 判据：它对下划线主机名（cdn_1.example.com，
     * 播放器与 OkHttp 都能连）返回 null host，会把合法直链误杀；改按
     * authority 形态自己判，端口也要合法。
     */
    fun validatePlayUrl(raw: String?): String {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty()) throw CustomSourceException("自定义源没有返回播放地址")
        if (url.length > MAX_PLAY_URL_CHARS) {
            throw CustomSourceException("自定义源返回的播放地址过长，已拒绝")
        }
        if (url.any { it.isWhitespace() || it.isISOControl() }) {
            throw CustomSourceException("自定义源返回的播放地址不合法")
        }
        val match = PLAY_URL.matchEntire(url)
            ?: throw CustomSourceException("自定义源返回的不是 http/https 直链，已拒绝")
        val authority = match.groupValues[2]
        val path = match.groupValues[3]
        if ('@' in authority) {
            throw CustomSourceException("自定义源返回的不是 http/https 直链，已拒绝")
        }
        // 反斜杠在 authority/path 里会被部分解析器当斜杠读，形态歧义直接拒
        if ('\\' in authority || '\\' in path) {
            throw CustomSourceException("自定义源返回的播放地址不合法")
        }
        val host = parseAuthorityHost(authority)
            ?: throw CustomSourceException("自定义源返回的不是 http/https 直链，已拒绝")
        if (host.isBlank()) {
            throw CustomSourceException("自定义源返回的不是 http/https 直链，已拒绝")
        }
        if (Regex("""/er{1,2}or\.mp3""", RegexOption.IGNORE_CASE).containsMatchIn(url)) {
            throw CustomSourceException("自定义源返回的是错误占位音频")
        }
        return url
    }


    /**
     * 脚本交回的地址解析：本地网关形态的脚本常交回相对代理路径
     * （/api/v1/file/...），与网关通道同一口径——按脚本自己最后
     * 一次请求的基准解析成绝对地址再过 [validatePlayUrl]。
     * 这不放宽安全边界：解析出的绝对地址脚本本来就能直接交回，
     * 形态校验与元数据封禁（调用方 validateReturnedUrl）照常全过；
     * javascript:/file:/userinfo/占位音频在解析后仍被拒。
     */
    fun resolveReturnedUrl(raw: String?, baseUrl: String?): String {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty()) throw CustomSourceException("自定义源没有返回播放地址")
        if (url.any { it.isWhitespace() || it.isISOControl() } || '\\' in url) {
            throw CustomSourceException("自定义源返回的播放地址不合法")
        }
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

    /** authority → host；端口存在时必须合法，IPv6 必须带方括号且闭合 */
    private fun parseAuthorityHost(authority: String): String? {
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close <= 1) return null
            val rest = authority.substring(close + 1)
            if (rest.isNotEmpty() && !isValidPortSuffix(rest)) return null
            return authority.substring(1, close)
        }
        val colon = authority.lastIndexOf(':')
        if (colon < 0) return authority
        if (!isValidPortSuffix(authority.substring(colon))) return null
        return authority.substring(0, colon)
    }

    private fun isValidPortSuffix(suffix: String): Boolean {
        if (!suffix.startsWith(":") || suffix.length == 1) return false
        val port = suffix.substring(1).toIntOrNull() ?: return false
        return port in 1..65535
    }
}
