package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.network.account.CookieHeaders
import com.yieyu.core.network.account.PlatformAccountStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 平台直连解析（解析优先级里的「平台直连」通道）：客户端直连各平台
 * 官方接口取播放直链，匿名优先，登录只作增强（cookie 经 [PlatformHttp]
 * 白名单只发平台自有域名，绝不发解析网关/CDN）。
 *
 * 2026-12-11 匿名实测（只探元数据与直链 Range 可达性，不下完整音频）：
 * - 酷狗 `m.kugou.com/app/i/getSongInfo.php?cmd=playInfo&hash=`：
 *   免费曲目 status=1 给 128k mp3 直链（Range 206）；付费曲目 status=0
 *   「需要付费」、url 为空。wwwapi getdata 现回 SSA 验证、tracker 回
 *   errcode=20028，都不可用，不走。
 * - 哔哩 `x/player/pagelist` + `x/player/playurl?fnval=16`：dash 音频流
 *   （30280 约 192k AAC）匿名可达，但 CDN 认 Referer，缺了回 403。
 * - 汽水 `luna/h5/track_v2`：video_model 给明文 m4a（无 enca/senc 盒）；
 *   版权曲目匿名只有 30–60 秒试听，靠 video_duration 与 track.duration
 *   比对拦截，绝不拿试听冒充全曲。网关给的汽水直链是 CENC 加密的
 *   （enca/sinf/schm/tenc/senc 盒实测），本机无解密，见 MusicApiServiceImpl。
 * - QQ `u.y.qq.com` musicu vkey：匿名回 retcode=104009（invalidq）、
 *   purl 为空，免费曲目也一样——直连必须登录（comm.authst=musickey）。
 *   未登录直接如实报错引导登录，不浪费一次注定失败的请求。
 *
 * 网易云/酷我网关解析本就全通，不重复造直连（返回 null 跳过本通道）；
 * JOOX/番茄无匿名路径，同样返回 null，能力标签已如实标注未接入。
 */
@Singleton
class DirectPlayResolver @Inject constructor(
    client: okhttp3.OkHttpClient,
    private val json: Json,
    private val accountStore: PlatformAccountStore,
) : ChannelPlayUrlProvider {

    private val http = PlatformHttp(client, json, accountStore)

    override val channel: ResolveChannel = ResolveChannel.DIRECT

    override suspend fun resolve(song: Song, quality: AudioQuality): PlayUrl? =
        resolveDirect(song, quality)?.let { resolved ->
            PlayUrl(
                url = resolved.url,
                quality = resolved.quality,
                expiresAt = resolved.expiresAtMs,
                headers = resolved.headers,
                encrypted = resolved.encrypted,
                fallbackUrl = resolved.fallbackUrl,
            )
        }

    /** 下载与播放共用同一条直连链（下载要 ResolvedPlay 形态） */
    suspend fun resolveDirect(song: Song, quality: AudioQuality): ResolvedPlay? =
        when (song.source) {
            MusicPlatform.QQ -> resolveQq(song, quality)
            MusicPlatform.KUGOU -> resolveKugou(song)
            MusicPlatform.BILIBILI -> resolveBilibili(song, quality)
            MusicPlatform.QISHUI -> resolveQishui(song, quality)
            else -> null
        }

    // ------------------------------------------------------------------ QQ

    private suspend fun resolveQq(song: Song, quality: AudioQuality): ResolvedPlay {
        val mid = song.id.trim()
        if (mid.isEmpty()) throw SourceError(400, "这首歌没有 QQ songmid")
        val cookie = accountStore.cookie(MusicPlatform.QQ)
        val musickey = CookieHeaders.value(cookie, "qm_keyst")
            ?: CookieHeaders.value(cookie, "qqmusic_key")
        val uin = accountStore.extra(MusicPlatform.QQ, "uin")
            ?: CookieHeaders.value(cookie, "uin")?.removePrefix("o")
        if (!accountStore.account(MusicPlatform.QQ).isLoggedIn ||
            musickey.isNullOrBlank() || uin.isNullOrBlank()
        ) {
            // 实测匿名 vkey 恒回 104009；如实引导登录，网关通道随后兜底
            throw SourceError(401, "QQ 直连播放需先登录（设置→平台账号），匿名取流被服务端拒绝")
        }
        var lastRetcode: Int? = null
        for (tier in qqTiers(quality)) {
            val body = buildJsonObject {
                put("comm", buildJsonObject {
                    put("ct", 24)
                    put("cv", 0)
                    put("uin", uin)
                    // musickey 只发往 u.y.qq.com（本请求），不进网关/日志
                    put("authst", musickey)
                })
                put("req_0", buildJsonObject {
                    put("module", "vkey.GetVkeyServer")
                    put("method", "CgiGetVkey")
                    put("param", buildJsonObject {
                        put("guid", "1234567890")
                        putJsonArray("songmid") { add(kotlinx.serialization.json.JsonPrimitive(mid)) }
                        putJsonArray("songtype") { add(kotlinx.serialization.json.JsonPrimitive(0)) }
                        put("uin", uin)
                        put("loginflag", 1)
                        put("platform", "20")
                        putJsonArray("filename") {
                            add(kotlinx.serialization.json.JsonPrimitive(tier.filename(mid)))
                        }
                    })
                })
            }.toString()
            val text = http.postText(
                "https://u.y.qq.com/cgi-bin/musicu.fcg",
                MusicPlatform.QQ.label,
                body = body,
                headers = mapOf("Referer" to "https://y.qq.com/"),
            )
            val root = PlatformHttp.parseJsonObject(text, json)
                ?: throw SourceError(502, "QQ 取流返回的不是 JSON")
            val parsed = parseQqVkey(root)
            if (parsed.url != null) {
                return ResolvedPlay(
                    url = SourceProtocol.toHttps(parsed.url),
                    quality = tier.quality,
                    expiresAtMs = null,
                    encrypted = false,
                    fallbackUrl = parsed.url.takeIf { it != SourceProtocol.toHttps(it) },
                )
            }
            lastRetcode = parsed.retcode
            // 104009 是登录态问题，降档也救不了
            if (parsed.retcode == QQ_RETCODE_NEED_LOGIN) break
        }
        throw SourceError(
            403,
            if (lastRetcode == QQ_RETCODE_NEED_LOGIN) {
                "QQ 登录可能已过期，请重新登录后再播"
            } else {
                "QQ 这首取不到直链（付费/VIP 曲目或无版权，retcode=$lastRetcode）"
            },
        )
    }

    // ---------------------------------------------------------------- 酷狗

    private suspend fun resolveKugou(song: Song): ResolvedPlay {
        val hash = song.id.trim().lowercase()
        if (hash.isEmpty()) throw SourceError(400, "这首歌没有酷狗 hash")
        val root = http.getJsonObject(
            "https://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo" +
                "&hash=${PlatformHttp.encode(hash)}",
            MusicPlatform.KUGOU.label,
        ) ?: throw SourceError(502, "酷狗播放接口返回的不是 JSON")
        return parseKugouPlayInfo(root)
            ?: throw SourceError(
                403,
                if (accountStore.account(MusicPlatform.KUGOU).isLoggedIn) {
                    "酷狗这首需要付费/VIP，当前账号也取不到直链"
                } else {
                    "酷狗这首需要付费/VIP，匿名直连拿不到（登录 VIP 账号后可直连）"
                },
            )
    }

    // ---------------------------------------------------------------- 哔哩

    private suspend fun resolveBilibili(song: Song, quality: AudioQuality): ResolvedPlay {
        val bvid = song.id.trim()
        if (!bvid.startsWith("BV")) throw SourceError(400, "这首歌没有哔哩 bvid")
        val pageRoot = http.getJsonObject(
            "https://api.bilibili.com/x/player/pagelist?bvid=${PlatformHttp.encode(bvid)}",
            MusicPlatform.BILIBILI.label,
            headers = BILIBILI_HEADERS,
        ) ?: throw SourceError(502, "哔哩分P接口返回的不是 JSON")
        val cid = parseBilibiliCid(pageRoot)
            ?: throw SourceError(404, "哔哩视频不存在或已下架（pagelist 无分P）")
        val playRoot = http.getJsonObject(
            "https://api.bilibili.com/x/player/playurl?bvid=${PlatformHttp.encode(bvid)}" +
                "&cid=$cid&fnval=16&fourk=1&qn=64",
            MusicPlatform.BILIBILI.label,
            headers = BILIBILI_HEADERS,
        ) ?: throw SourceError(502, "哔哩播放接口返回的不是 JSON")
        val code = playRoot.int("code")
        if (code != null && code != 0) {
            throw SourceError(
                if (code in 100..599) code else 403,
                "哔哩播放接口拒绝（code=$code）" +
                    if (code == -403 || code == -404) "，可能需要登录或视频已下架" else "",
            )
        }
        return parseBilibiliDashAudio(playRoot, quality)
            ?: throw SourceError(404, "哔哩这个视频没有可用的音频流")
    }

    // ---------------------------------------------------------------- 汽水

    private suspend fun resolveQishui(song: Song, quality: AudioQuality): ResolvedPlay {
        val trackId = song.id.trim()
        if (trackId.isEmpty()) throw SourceError(400, "这首歌没有汽水 track id")
        val root = http.getJsonObject(
            "https://api.qishui.com/luna/h5/track_v2?track_id=${PlatformHttp.encode(trackId)}" +
                "&aid=386088&device_platform=web&channel=pc_web",
            MusicPlatform.QISHUI.label,
        ) ?: throw SourceError(502, "汽水播放接口返回的不是 JSON")
        return when (val result = parseQishuiTrackPlayer(root, quality, json)) {
            is QishuiPlayResult.Full -> result.resolved
            is QishuiPlayResult.PreviewOnly -> throw SourceError(
                403,
                "汽水这首匿名只有 ${result.previewSeconds} 秒试听，完整版需登录汽水账号",
            )
            QishuiPlayResult.Unavailable ->
                throw SourceError(404, "汽水这首取不到播放直链（可能已下架）")
        }
    }

    private companion object {
        const val QQ_RETCODE_NEED_LOGIN = 104009
        val BILIBILI_HEADERS = mapOf(
            // 移动端 UA 实测回错误页；桌面 UA + Referer 才回 JSON（同搜索层）
            "User-Agent" to
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Referer" to "https://www.bilibili.com/",
        )
    }
}

// ---------------------------------------------------------------------------
// 纯函数解析（单测直接喂实测样本形态）
// ---------------------------------------------------------------------------

/** QQ vkey 文件名前缀档位：F000=FLAC / M800=320k / M500=128k */
internal data class QqTier(val quality: AudioQuality, val prefix: String, val ext: String) {
    fun filename(mid: String): String = "$prefix$mid.$ext"
}

internal fun qqTiers(requested: AudioQuality): List<QqTier> {
    val all = listOf(
        QqTier(AudioQuality.FLAC, "F000", "flac"),
        QqTier(AudioQuality.HIGH, "M800", "mp3"),
        QqTier(AudioQuality.STANDARD, "M500", "mp3"),
    )
    // 从请求档往下试；请求比 FLAC 还高（24bit/Master）也只到 FLAC 为止
    return all.filter { it.quality.ordinal <= maxOf(requested.ordinal, AudioQuality.STANDARD.ordinal) }
        .ifEmpty { all.takeLast(1) }
}

internal data class QqVkeyResult(val url: String?, val retcode: Int?)

internal fun parseQqVkey(root: JsonObject): QqVkeyResult {
    val data = ((root["req_0"] as? JsonObject)?.get("data") as? JsonObject)
        ?: return QqVkeyResult(null, root.int("code"))
    val retcode = data.int("retcode")
    val info = ((data["midurlinfo"] as? JsonArray)?.firstOrNull() as? JsonObject)
    val purl = info?.str("purl")
    val sip = ((data["sip"] as? JsonArray)?.firstOrNull()
        as? kotlinx.serialization.json.JsonPrimitive)?.content
    if (purl.isNullOrBlank() || sip.isNullOrBlank()) return QqVkeyResult(null, retcode)
    return QqVkeyResult(sip + purl, retcode)
}

/** 酷狗 playInfo：status=1 且 url 非空才算拿到；付费曲目 status=0/url 空 */
internal fun parseKugouPlayInfo(root: JsonObject): ResolvedPlay? {
    if (root.int("status") != 1) return null
    val url = root.str("url")?.takeIf { SourceProtocol.isValidHttpUrl(it) } ?: return null
    val bitRate = root.int("bitRate") ?: 128
    val https = SourceProtocol.toHttps(url)
    return ResolvedPlay(
        url = https,
        quality = when {
            bitRate >= 900 -> AudioQuality.FLAC
            bitRate >= 256 -> AudioQuality.HIGH
            else -> AudioQuality.STANDARD
        },
        expiresAtMs = null,
        encrypted = false,
        fallbackUrl = url.takeIf { it != https },
    )
}

internal fun parseBilibiliCid(root: JsonObject): Long? {
    if ((root.int("code") ?: 0) != 0) return null
    val first = ((root["data"] as? JsonArray)?.firstOrNull() as? JsonObject) ?: return null
    return first.long("cid")?.takeIf { it > 0 }
}

/**
 * 哔哩 dash 音频流挑选：HIGH 及以上取最高码率（30280 约 192k，
 * 大会员登录时可能有 30251 FLAC）；STANDARD 取不超过约 128k 的最高档。
 * 直链必须带 Referer（实测缺了 CDN 回 403），随 ResolvedPlay.headers 走。
 */
internal fun parseBilibiliDashAudio(root: JsonObject, requested: AudioQuality): ResolvedPlay? {
    val dash = ((root["data"] as? JsonObject)?.get("dash") as? JsonObject) ?: return null
    val audios = (dash["audio"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    val streams = audios.mapNotNull { item ->
        val url = item.str("baseUrl") ?: item.str("base_url") ?: return@mapNotNull null
        if (!SourceProtocol.isValidHttpUrl(url)) return@mapNotNull null
        BilibiliStream(
            url = url,
            bandwidth = item.long("bandwidth") ?: 0L,
            codecs = item.str("codecs").orEmpty(),
        )
    }
    if (streams.isEmpty()) return null
    val chosen = if (requested == AudioQuality.STANDARD) {
        streams.filter { it.bandwidth in 1..140_000 }.maxByOrNull { it.bandwidth }
            ?: streams.minByOrNull { it.bandwidth }!!
    } else {
        streams.maxByOrNull { it.bandwidth }!!
    }
    val deadline = Regex("[?&]deadline=(\\d+)").find(chosen.url)
        ?.groupValues?.get(1)?.toLongOrNull()
    return ResolvedPlay(
        url = chosen.url,
        quality = when {
            chosen.codecs.contains("fLaC", ignoreCase = true) -> AudioQuality.FLAC
            chosen.bandwidth >= 150_000 -> AudioQuality.HIGH
            else -> AudioQuality.STANDARD
        },
        expiresAtMs = deadline?.times(1000L),
        encrypted = false,
        headers = mapOf("Referer" to "https://www.bilibili.com/"),
    )
}

private data class BilibiliStream(val url: String, val bandwidth: Long, val codecs: String)

internal sealed interface QishuiPlayResult {
    data class Full(val resolved: ResolvedPlay) : QishuiPlayResult
    data class PreviewOnly(val previewSeconds: Long) : QishuiPlayResult
    data object Unavailable : QishuiPlayResult
}

/**
 * 汽水 h5 track_v2 解析。video_model 是嵌套的 JSON 字符串；
 * 全曲/试听靠 video_duration 与 track.duration 比对（实测版权曲目
 * 匿名 video_duration 只有 30–60 秒、media_id 等于 audition vid）。
 * 试听绝不冒充全曲：返回 [QishuiPlayResult.PreviewOnly] 由上层如实报错。
 */
internal fun parseQishuiTrackPlayer(
    root: JsonObject,
    requested: AudioQuality,
    json: Json,
): QishuiPlayResult {
    val track = root["track"] as? JsonObject
    val trackDurationMs = track?.long("duration") ?: 0L
    val player = root["track_player"] as? JsonObject ?: return QishuiPlayResult.Unavailable
    val modelText = (player["video_model"] as? kotlinx.serialization.json.JsonPrimitive)?.content
    val model = modelText?.let { PlatformHttp.parseJsonObject(it, json) }
        ?: (player["video_model"] as? JsonObject)
        ?: return QishuiPlayResult.Unavailable
    val videoDurationSec = (model["video_duration"] as? kotlinx.serialization.json.JsonPrimitive)
        ?.content?.toDoubleOrNull() ?: 0.0
    val gears = ((model["video_list"] as? JsonArray)?.mapNotNull { it as? JsonObject }).orEmpty()
        .mapNotNull { item ->
            val url = item.str("main_url")?.takeIf { SourceProtocol.isValidHttpUrl(it) }
                ?: return@mapNotNull null
            val meta = item["video_meta"] as? JsonObject
            QishuiGear(
                url = url,
                quality = meta?.str("quality").orEmpty(),
                bitrate = meta?.long("bitrate") ?: 0L,
            )
        }
    if (gears.isEmpty()) return QishuiPlayResult.Unavailable
    // 全曲判定：流时长达到曲目时长的 95%（两边取整误差实测在 1 秒内）；
    // 曲目时长未知时只认超过 90 秒的流（试听上限实测 60 秒）
    val isFull = if (trackDurationMs > 0) {
        videoDurationSec * 1000 >= trackDurationMs * 0.95
    } else {
        videoDurationSec > 90
    }
    if (!isFull) return QishuiPlayResult.PreviewOnly(videoDurationSec.toLong().coerceAtLeast(0L))
    val chosen = if (requested == AudioQuality.STANDARD) {
        gears.firstOrNull { it.quality == "higher" }
            ?: gears.sortedBy { it.bitrate }.getOrNull(gears.size / 2)
            ?: gears.first()
    } else {
        gears.firstOrNull { it.quality == "highest" } ?: gears.maxByOrNull { it.bitrate }!!
    }
    val expireAt = player.long("expire_at") ?: root.long("expire_at")
    return QishuiPlayResult.Full(
        ResolvedPlay(
            url = chosen.url,
            // 直连最高档约 256k AAC，如实报 HIGH，不冒充无损
            quality = if (chosen.bitrate >= 150_000) AudioQuality.HIGH else AudioQuality.STANDARD,
            expiresAtMs = expireAt?.times(1000L),
            encrypted = false,
        ),
    )
}

private data class QishuiGear(val url: String, val quality: String, val bitrate: Long)
