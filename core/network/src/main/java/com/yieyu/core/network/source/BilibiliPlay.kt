package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPart
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.SongPartsRepository
import com.yieyu.core.network.account.PlatformAccountStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * 哔哩播放链的纯解析与分P仓库（取流在 [DirectPlayResolver]，搜索在
 * [BilibiliSearchProvider]，三处共用这里的 id 形态与 dash 挑选规则）。
 *
 * 2026-12-11 匿名实测（桌面 UA + Referer，只探元数据与直链 Range）：
 * - `x/player/pagelist?bvid=`：data[] 每项 cid/page/part/duration(秒)，
 *   多P视频如 BV1Vx41157o7 共 70P；P2 的 cid 单独 playurl 可播，
 *   dash.duration 与该P时长一致。
 * - `x/player/playurl`：dash.audio 三档 AAC（30216 约 64k / 30232 约
 *   82k / 30280 约 184k）；dash.dolby 与 dash.flac 节点匿名也存在，
 *   但分别是 `{type:0, audio:null}` 与 `{display:true, audio:null}`——
 *   Hi-Res(30251)/杜比全景声(30250) 的实际流要大会员登录才下发，
 *   登录 cookie 经 [PlatformHttp] 白名单只发 bilibili.com 域名。
 * - 匿名 qn 被服务端封顶 64（720P），accept_quality 仍列到 120；
 *   fnval 加 AV1(2048) 只多回视频变体，音频档位不变——纯音频播放
 *   不请求视频相关位，响应更小。
 * - 音频直链 Range 请求回 206；CDN 认 Referer（历史实测缺了 403），
 *   直链请求头始终带 Referer。
 */

/** 哔哩接口统一请求头：移动端 UA 实测回错误页，桌面 UA + Referer 才回 JSON */
internal val BILIBILI_DESKTOP_HEADERS = mapOf(
    "User-Agent" to
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
    "Referer" to "https://www.bilibili.com/",
)

// ---------------------------------------------------------------------------
// 歌曲 id 形态：BVxxx（默认 P1）/ BVxxx#页码（选定的分P）
// ---------------------------------------------------------------------------

private val BILIBILI_ID_REGEX = Regex("^(BV[0-9A-Za-z]+)(?:#(\\d+))?$")

/** 解析哔哩歌曲 id → (bvid, 页码)；不是哔哩 id 形态返回 null */
internal fun bilibiliIdParts(songId: String): Pair<String, Int>? {
    val match = BILIBILI_ID_REGEX.matchEntire(songId.trim()) ?: return null
    val page = match.groupValues[2].toIntOrNull() ?: 1
    if (page < 1) return null
    return match.groupValues[1] to page
}

/** 分P变体的歌曲 id：P1 不带后缀，与搜索/收藏夹导入的老数据同形 */
internal fun bilibiliPartSongId(bvid: String, page: Int): String =
    if (page <= 1) bvid else "$bvid#$page"

// ---------------------------------------------------------------------------
// 分P列表
// ---------------------------------------------------------------------------

internal data class BilibiliPage(
    val page: Int,
    val cid: Long,
    val part: String,
    val durationMs: Long,
)

/** pagelist 响应 → 分P列表（按 page 升序）；code!=0 或无数据返回空 */
internal fun parseBilibiliPagelist(root: JsonObject): List<BilibiliPage> {
    if ((root.int("code") ?: 0) != 0) return emptyList()
    val data = root["data"] as? JsonArray ?: return emptyList()
    return data.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val cid = item.long("cid")?.takeIf { it > 0 } ?: return@mapNotNull null
        val page = item.int("page")?.takeIf { it >= 1 } ?: return@mapNotNull null
        BilibiliPage(
            page = page,
            cid = cid,
            part = item.str("part").orEmpty(),
            durationMs = (item.long("duration") ?: 0L).coerceAtLeast(0L) * 1000L,
        )
    }.sortedBy { it.page }
}

/** 第一P的 cid（老调用点兼容）；新代码用 [parseBilibiliPagelist] 按页选 */
internal fun parseBilibiliCid(root: JsonObject): Long? =
    parseBilibiliPagelist(root).firstOrNull()?.cid

/**
 * 把一P做成可播的歌曲变体：标题换分P名（空则「P页码」），
 * 原视频标题降为专辑位作上下文（与分P名相同则不重复），
 * 时长换这一P的（pagelist 没给时保留原时长）。
 */
internal fun bilibiliPartSong(song: Song, bvid: String, page: BilibiliPage): Song {
    val title = page.part.takeIf { it.isNotBlank() } ?: "P${page.page}"
    return song.copy(
        id = bilibiliPartSongId(bvid, page.page),
        title = title,
        album = song.title.takeIf { it.isNotBlank() && it != title } ?: song.album,
        durationMs = page.durationMs.takeIf { it > 0 } ?: song.durationMs,
    )
}

/** 分P列表仓库：歌曲菜单「选择分P」的数据源 */
@Singleton
class BilibiliPartsRepository @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    accountStore: PlatformAccountStore,
) : SongPartsRepository {

    private val http = PlatformHttp(client, json, accountStore)

    override suspend fun parts(song: Song): List<SongPart> {
        if (song.source != MusicPlatform.BILIBILI) return emptyList()
        val (bvid, _) = bilibiliIdParts(song.id)
            ?: throw SourceError(400, "这首歌没有哔哩 bvid")
        val root = http.getJsonObject(
            "https://api.bilibili.com/x/player/pagelist?bvid=${PlatformHttp.encode(bvid)}",
            MusicPlatform.BILIBILI.label,
            headers = BILIBILI_DESKTOP_HEADERS,
        ) ?: throw SourceError(502, "哔哩分P接口返回的不是 JSON")
        val pages = parseBilibiliPagelist(root)
        if (pages.isEmpty()) {
            throw SourceError(404, "哔哩视频不存在或已下架（pagelist 无分P）")
        }
        return pages.map { page ->
            val variant = bilibiliPartSong(song, bvid, page)
            SongPart(
                page = page.page,
                title = variant.title,
                durationMs = variant.durationMs,
                song = variant,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// playurl 请求参数：qn / fnval 按用户音质档位
// ---------------------------------------------------------------------------

/**
 * fnval 位掩码（官方定义）：16=DASH、64=HDR、128=4K、256=杜比音频、
 * 512=杜比视界、1024=8K、2048=AV1。纯音频只请求 DASH，最高两档
 * 额外请求杜比音频位——Hi-Res/杜比节点随之（在大会员登录时）下发；
 * 视频相关位只会让响应多回一堆用不上的视频流，不请求。
 */
internal object BilibiliFnval {
    const val DASH = 16
    const val DOLBY_AUDIO = 256
}

internal data class BilibiliPlayParams(val qn: Int, val fnval: Int, val fourk: Int)

/**
 * 音质档位 → playurl 参数。qn 是视频清晰度（16=360P/32=480P/64=720P/
 * 80=1080P/112=1080P+/120=4K），DASH 下音频档位不由 qn 决定，
 * 但高档位请求更高的 qn 与服务端权益判定对齐（匿名实测封顶 64，
 * 登录/大会员按权益放行）；fourk 只在请求 4K 时置 1。
 */
internal fun bilibiliPlayParams(requested: AudioQuality): BilibiliPlayParams =
    when (requested) {
        AudioQuality.STANDARD -> BilibiliPlayParams(
            qn = 32,
            fnval = BilibiliFnval.DASH,
            fourk = 0,
        )
        AudioQuality.HIGH -> BilibiliPlayParams(
            qn = 64,
            fnval = BilibiliFnval.DASH,
            fourk = 0,
        )
        AudioQuality.FLAC -> BilibiliPlayParams(
            qn = 80,
            fnval = BilibiliFnval.DASH or BilibiliFnval.DOLBY_AUDIO,
            fourk = 0,
        )
        AudioQuality.FLAC_24BIT -> BilibiliPlayParams(
            qn = 112,
            fnval = BilibiliFnval.DASH or BilibiliFnval.DOLBY_AUDIO,
            fourk = 0,
        )
        AudioQuality.MASTER -> BilibiliPlayParams(
            qn = 120,
            fnval = BilibiliFnval.DASH or BilibiliFnval.DOLBY_AUDIO,
            fourk = 1,
        )
    }

// ---------------------------------------------------------------------------
// dash 音频流挑选（含 flac / dolby 节点）
// ---------------------------------------------------------------------------

/** 音频流种类：决定挑选优先级与如实上报的音质档位 */
internal enum class BilibiliAudioKind { AAC, DOLBY, FLAC }

internal data class BilibiliStream(
    val url: String,
    val bandwidth: Long,
    val codecs: String,
    val kind: BilibiliAudioKind,
)

/**
 * 从 dash 三个节点收集音频流：
 * - `dash.audio[]`：常规 AAC（30216/30232/30280）；
 * - `dash.dolby.audio`：杜比全景声（30250，E-AC-3），对象或数组形态都认，
 *   匿名实测为 `{type:0, audio:null}`；
 * - `dash.flac.audio`：Hi-Res FLAC（30251），同上，匿名实测
 *   `{display:true, audio:null}`，display 只表示视频有 Hi-Res 源。
 * 节点里的流也按 id 兜底判种类（30251/30250 万一混进 audio[] 不误判）。
 */
internal fun parseBilibiliDashStreams(dash: JsonObject): List<BilibiliStream> {
    fun streamOf(item: JsonObject, nodeKind: BilibiliAudioKind): BilibiliStream? {
        val url = item.str("baseUrl") ?: item.str("base_url") ?: return null
        if (!SourceProtocol.isValidHttpUrl(url)) return null
        val kind = when (item.int("id")) {
            30251 -> BilibiliAudioKind.FLAC
            30250 -> BilibiliAudioKind.DOLBY
            else -> nodeKind
        }
        return BilibiliStream(
            url = url,
            bandwidth = item.long("bandwidth") ?: 0L,
            codecs = item.str("codecs").orEmpty(),
            kind = kind,
        )
    }

    fun streamsOf(node: JsonObject?, nodeKind: BilibiliAudioKind): List<BilibiliStream> =
        when (val audio = node?.get("audio")) {
            is JsonObject -> listOfNotNull(streamOf(audio, nodeKind))
            is JsonArray -> audio.mapNotNull { element ->
                (element as? JsonObject)?.let { streamOf(it, nodeKind) }
            }
            else -> emptyList()
        }

    val regular = (dash["audio"] as? JsonArray).orEmpty().mapNotNull { element ->
        (element as? JsonObject)?.let { streamOf(it, BilibiliAudioKind.AAC) }
    }
    return regular +
        streamsOf(dash["dolby"] as? JsonObject, BilibiliAudioKind.DOLBY) +
        streamsOf(dash["flac"] as? JsonObject, BilibiliAudioKind.FLAC)
}

/**
 * 按用户档位挑流（取不到所选档位自动降档，上报实际档位不冒充）：
 * - STANDARD：不超过约 128k 的最高 AAC（30232），没有则最低档；
 * - HIGH：最高 AAC（30280 约 192k），不越档拿 FLAC/杜比省流量；
 * - FLAC：Hi-Res FLAC 优先，没有则最高 AAC，杜比只作最后兜底
 *   （杜比是有损沉浸声，不拿它冒充无损请求）；
 * - FLAC_24BIT / MASTER：FLAC > 杜比全景声 > 最高 AAC。
 * 直链必须带 Referer（CDN 认它），随 ResolvedPlay.headers 走。
 */
internal fun parseBilibiliDashAudio(root: JsonObject, requested: AudioQuality): ResolvedPlay? {
    val dash = ((root["data"] as? JsonObject)?.get("dash") as? JsonObject) ?: return null
    val streams = parseBilibiliDashStreams(dash)
    if (streams.isEmpty()) return null
    val aac = streams.filter { it.kind == BilibiliAudioKind.AAC }
    val flac = streams.filter { it.kind == BilibiliAudioKind.FLAC }
        .maxByOrNull { it.bandwidth }
    val dolby = streams.filter { it.kind == BilibiliAudioKind.DOLBY }
        .maxByOrNull { it.bandwidth }
    val bestAac = aac.maxByOrNull { it.bandwidth }
    val chosen = when (requested) {
        AudioQuality.STANDARD ->
            aac.filter { it.bandwidth in 1..140_000 }.maxByOrNull { it.bandwidth }
                ?: aac.minByOrNull { it.bandwidth }
                ?: streams.minByOrNull { it.bandwidth }
        AudioQuality.HIGH -> bestAac ?: dolby ?: flac
        AudioQuality.FLAC -> flac ?: bestAac ?: dolby
        AudioQuality.FLAC_24BIT, AudioQuality.MASTER -> flac ?: dolby ?: bestAac
    } ?: return null
    val deadline = Regex("[?&]deadline=(\\d+)").find(chosen.url)
        ?.groupValues?.get(1)?.toLongOrNull()
    return ResolvedPlay(
        url = chosen.url,
        quality = when (chosen.kind) {
            // 30251 是 Hi-Res FLAC，如实报 24bit 档
            BilibiliAudioKind.FLAC -> AudioQuality.FLAC_24BIT
            // 杜比全景声是有损 E-AC-3，码率再高也只报 HIGH，不冒充无损
            BilibiliAudioKind.DOLBY -> AudioQuality.HIGH
            BilibiliAudioKind.AAC ->
                if (chosen.bandwidth >= 150_000) AudioQuality.HIGH else AudioQuality.STANDARD
        },
        expiresAtMs = deadline?.times(1000L),
        encrypted = false,
        headers = mapOf("Referer" to "https://www.bilibili.com/"),
    )
}
