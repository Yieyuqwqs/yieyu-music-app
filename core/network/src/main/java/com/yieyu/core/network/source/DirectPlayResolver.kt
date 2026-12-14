package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.CredentialPurpose
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.network.account.CookieHeaders
import com.yieyu.core.network.account.PlatformAccountStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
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
 *   「需要付费」、url 为空。已登录时官方 Web 签名路径
 *   `wwwapi.kugou.com/play/songinfo`（见 [KugouWwwapi]，带用户自己的
 *   cookie/token/dfid 按权益出链）：高音质先走它、失败回退
 *   playInfo，标准档付费曲目 playInfo 无链后再走它；匿名
 *   songinfo 实测回 SSA 风控 30020，故匿名不走、只用 playInfo。
 *   tracker 回 errcode=20028，不走。
 * - 哔哩 `x/player/pagelist` + `x/player/playurl?fnval=16`：dash 音频流
 *   （30280 约 192k AAC）匿名可达，但 CDN 认桌面 UA + Referer，
 *   缺任一回 403；backupUrl 备用链随直链保留为 fallback。
 * - 汽水 `luna/h5/track_v2`：video_model 给明文 m4a（无 enca/senc 盒）；
 *   版权曲目匿名只有 30–60 秒试听，靠 video_duration 与 track.duration
 *   比对拦截，绝不拿试听冒充全曲。网关给的汽水直链是 CENC 加密的
 *   （enca/sinf/schm/tenc/senc 盒实测），本机无解密，见 MusicApiServiceImpl。
 * - QQ `u.y.qq.com` musicu vkey：匿名回 retcode=104009（invalidq）、
 *   purl 为空，免费曲目也一样——直连必须登录（comm.authst=musickey）。
 *   未登录直接如实报错引导登录，不浪费一次注定失败的请求。登录后
 *   FLAC/320/128 三档文件名合并一次请求、guid 每请求随机。
 *
 * 网易云/酷我网关解析本就全通，不重复造直连（返回 null 跳过本通道）；
 * JOOX 走 web_get_songinfo 直连（见 JooxSearchProvider，地区受限
 * code=-2 如实报错）；番茄无路径，返回 null，标签如实标注未接入。
 */
@Singleton
class DirectPlayResolver @Inject constructor(
    client: okhttp3.OkHttpClient,
    private val json: Json,
    private val accountStore: PlatformAccountStore,
) : ChannelPlayUrlProvider {

    private val http = PlatformHttp(
        client, json, accountStore,
        credentialPurpose = CredentialPurpose.RESOLVE,
    )

    override val channel: ResolveChannel = ResolveChannel.DIRECT

    override suspend fun resolve(song: Song, quality: AudioQuality): PlayUrl? =
        resolveDirect(song, quality)?.let { resolved ->
            PlayUrl(
                url = resolved.url,
                quality = resolved.quality,
                expiresAt = resolved.expiresAtMs,
                headers = resolved.headers,
                encrypted = resolved.encrypted,
                encryption = resolved.encryption,
                fallbackUrl = resolved.fallbackUrl,
                backupUrl = resolved.backupUrl,
            )
        }

    /** 下载与播放共用同一条直连链（下载要 ResolvedPlay 形态） */
    suspend fun resolveDirect(song: Song, quality: AudioQuality): ResolvedPlay? =
        when (song.source) {
            MusicPlatform.QQ -> resolveQq(song, quality)
            MusicPlatform.KUGOU -> resolveKugou(song, quality)
            MusicPlatform.BILIBILI -> resolveBilibili(song, quality)
            MusicPlatform.QISHUI -> resolveQishui(song, quality)
            MusicPlatform.JOOX -> resolveJoox(song, quality)
            else -> null
        }

    // ------------------------------------------------------------------ QQ

    private suspend fun resolveQq(song: Song, quality: AudioQuality): ResolvedPlay {
        val mid = song.id.trim()
        if (mid.isEmpty()) throw SourceError(400, "这首歌没有 QQ songmid")
        val cookie = accountStore.cookieForPurpose(MusicPlatform.QQ, CredentialPurpose.RESOLVE)
        val musickey = CookieHeaders.value(cookie, "qm_keyst")
            ?: CookieHeaders.value(cookie, "qqmusic_key")
        val uin = accountStore.extra(MusicPlatform.QQ, "uin")
            ?: CookieHeaders.value(cookie, "uin")?.removePrefix("o")
        // 门槛认凭据本身，不认派生登录态：expired 标志可能被瞬时
        // 失败毒化（cookie 完好却标过期），凭据在就发 vkey 让服务端
        // 判定，真过期回 104009 如实报错引导重登，不本地预判关死。
        if (musickey.isNullOrBlank() || uin.isNullOrBlank()) {
            // 实测匿名 vkey 恒回 104009；如实引导登录，网关通道随后兜底
            throw SourceError(
                401,
                if (!accountStore.credentialUse(MusicPlatform.QQ).allowResolve) {
                    "QQ 凭据用途「用于解析」已关（设置→平台账号），直连按匿名被服务端拒绝"
                } else {
                    "QQ 直连播放需先登录（设置→平台账号），匿名取流被服务端拒绝"
                },
            )
        }
        // 秒播：三档文件名合并进一次 vkey 请求（songmid/songtype/
        // filename 三个数组逐项对应，midurlinfo 逐项回 purl），
        // 不再每档一个请求并行对冲——一次往返就拿到全部档位判定，
        // 请求数也从至多 3 个降到 1 个。结果仍按档位从高到低取
        // 第一个有直链的，高档成功绝不拿低档冒充。
        val tiers = qqTiers(quality)
        val batch = qqVkey(mid, uin, musickey, tiers)
        batch.best?.let { entry ->
            val url = entry.url!!
            return ResolvedPlay(
                url = SourceProtocol.toHttps(url),
                quality = entry.tier.quality,
                expiresAtMs = null,
                encrypted = false,
                fallbackUrl = url.takeIf { it != SourceProtocol.toHttps(it) },
            )
        }
        if (batch.retcode == QQ_RETCODE_NEED_LOGIN) {
            throw SourceError(403, "QQ 登录可能已过期，请重新登录后再播")
        }
        throw SourceError(
            403,
            "QQ 这首取不到直链（付费/VIP 曲目或无版权，retcode=${batch.retcode}）",
        )
    }

    /** 单次 vkey 请求要齐全部档位（musickey 只发 u.y.qq.com） */
    private suspend fun qqVkey(
        mid: String,
        uin: String,
        musickey: String,
        tiers: List<QqTier>,
    ): QqVkeyBatch {
        val text = http.postText(
            "https://u.y.qq.com/cgi-bin/musicu.fcg",
            MusicPlatform.QQ.label,
            body = qqVkeyRequestBody(mid, uin, musickey, tiers, qqGuid()),
            headers = mapOf("Referer" to "https://y.qq.com/"),
        )
        val root = PlatformHttp.parseJsonObject(text, json)
            ?: throw SourceError(502, "QQ 取流返回的不是 JSON")
        return parseQqVkey(root, tiers)
    }

    // ---------------------------------------------------------------- 酷狗

    private suspend fun resolveKugou(song: Song, quality: AudioQuality): ResolvedPlay {
        val hash = song.id.trim().lowercase()
        if (hash.isEmpty()) throw SourceError(400, "这首歌没有酷狗 hash")
        // 用途「用于解析」关掉时按匿名走：不发 wwwapi 登录权益请求
        val loggedIn = accountStore.account(MusicPlatform.KUGOU).isLoggedIn &&
            accountStore.credentialUse(MusicPlatform.KUGOU).allowResolve
        // encode_album_audio_id 的来源是随歌保存的 alt id（搜索/
        // 歌单的 album_audio_id）；缺失/占位/脏形态判不可用，
        // 不发空值 wwwapi 请求，正确降级 playInfo（见 KugouWwwapi）
        val encodeAlbumAudioId =
            KugouWwwapi.encodeAlbumAudioIdOrNull(song.platformAltId)
        if (!loggedIn || encodeAlbumAudioId == null) {
            // 匿名 wwwapi 实测恒回 SSA 风控 30020，不浪费请求
            return kugouPlayInfoOrThrow(hash, loggedIn, songInfoErr = null)
        }
        if (quality == AudioQuality.STANDARD) {
            // 标准档先 playInfo：免费曲目单步 128k 出链，不平白
            // 多发 wwwapi、也不拿更高码率冒充 128k 档；付费曲目
            // playInfo 回「需要付费」无链时，再走 wwwapi 按登录
            // 权益出链（此前标准档付费歌直接报错，VIP 也播不了）。
            var playInfoFailure: Exception? = null
            try {
                parseKugouPlayInfo(kugouPlayInfoRoot(hash))?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                playInfoFailure = e
            }
            val result = kugouWwwapi(song, encodeAlbumAudioId)
            result.resolved?.let { return it }
            // playInfo 是网络/协议失败且 wwwapi 也没链：报 playInfo
            // 的原始失败，不把网络问题误报成「需要付费」
            playInfoFailure?.let { throw it }
            throw kugouPaidError(loggedIn, result.errCode)
        }
        // 高音质先走 wwwapi songinfo 签名路径（登录权益出链），失败
        // 回退 playInfo。秒播对冲：wwwapi 600ms 内没出结果（或已失败）
        // 就把 playInfo 并行发出去——wwwapi 成功且够快时 playInfo
        // 根本不发（不平白加请求）；wwwapi 慢/被 SSA 风控拒时，
        // 回退链已经在路上，不再串行叠加一整个往返（单步约 1.1–1.6 秒）。
        // 判定顺序不变：wwwapi 有链永远优先，不拿 128k 冒充高音质。
        return coroutineScope {
            val releasePlayInfo = CompletableDeferred<Unit>()
            val playInfo = async {
                withTimeoutOrNull(KUGOU_HEDGE_MS) { releasePlayInfo.await() }
                try {
                    Result.success(kugouPlayInfoRoot(hash))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure<JsonObject>(e)
                }
            }
            val result = try {
                kugouWwwapi(song, encodeAlbumAudioId)
            } catch (e: CancellationException) {
                playInfo.cancel()
                throw e
            }
            result.resolved?.let {
                playInfo.cancel()
                return@coroutineScope it
            }
            releasePlayInfo.complete(Unit)
            val root = playInfo.await().getOrThrow()
            parseKugouPlayInfo(root)
                ?: throw kugouPaidError(loggedIn, result.errCode)
        }
    }

    /**
     * wwwapi songinfo 一次尝试：拿到直链或拒绝 err_code；网络/
     * 非 JSON 失败收敛为无链无码，由调用方回退/如实报错。
     * cookie/token/dfid 只发 wwwapi.kugou.com（白名单逐跳重判）。
     */
    private suspend fun kugouWwwapi(
        song: Song,
        encodeAlbumAudioId: String,
    ): KugouSongInfoResult = try {
        val cookie = accountStore.cookieForPurpose(MusicPlatform.KUGOU, CredentialPurpose.RESOLVE)
        val root = http.getJsonObject(
            KugouWwwapi.signedUrl(
                encodeAlbumAudioId = encodeAlbumAudioId,
                dfid = CookieHeaders.value(cookie, "dfid") ?: "-",
                token = CookieHeaders.value(cookie, "token") ?: "",
                userid = CookieHeaders.value(cookie, "userid")
                    ?: accountStore.extra(MusicPlatform.KUGOU, "userid")
                    ?: "0",
            ),
            MusicPlatform.KUGOU.label,
            headers = mapOf("Referer" to "https://www.kugou.com/"),
        )
        root?.let { parseKugouSongInfo(it, song.durationMs) }
            ?: KugouSongInfoResult(null, null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        KugouSongInfoResult(null, null)
    }

    /** playInfo 原始响应；cookie 只在 https + kugou.com 白名单时注入 */
    private suspend fun kugouPlayInfoRoot(hash: String): JsonObject =
        http.getJsonObject(
            "https://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo" +
                "&hash=${PlatformHttp.encode(hash)}",
            MusicPlatform.KUGOU.label,
        ) ?: throw SourceError(502, "酷狗播放接口返回的不是 JSON")

    private suspend fun kugouPlayInfoOrThrow(
        hash: String,
        loggedIn: Boolean,
        songInfoErr: Int?,
    ): ResolvedPlay =
        parseKugouPlayInfo(kugouPlayInfoRoot(hash))
            ?: throw kugouPaidError(loggedIn, songInfoErr)

    private fun kugouPaidError(loggedIn: Boolean, songInfoErr: Int?): SourceError =
        SourceError(
            403,
            (if (loggedIn) {
                "酷狗这首需要付费/VIP，当前账号也取不到直链"
            } else {
                "酷狗这首需要付费/VIP，匿名直连拿不到（登录 VIP 账号后可直连）"
            }) + (songInfoErr?.let {
                "（wwwapi 通道回 err_code=$it" +
                    if (it == 30020) "，服务端风控验证未通过）" else "）"
            } ?: ""),
        )

    // ---------------------------------------------------------------- 哔哩

    private suspend fun resolveBilibili(song: Song, quality: AudioQuality): ResolvedPlay {
        // id 形态 BVxxx（默认 P1）/ BVxxx#页码（菜单里选定的分P），见 BilibiliPlay
        val (bvid, page) = bilibiliIdParts(song.id)
            ?: throw SourceError(400, "这首歌没有哔哩 bvid")
        // pagelist 省不掉（playurl 无 cid 实测 -400），但 cid 是静态
        // 属性：选分P/重复播放时走进程内缓存，串行步 2 → 1
        val pages = BilibiliPagelistCache.get(bvid) ?: run {
            val pageRoot = http.getJsonObject(
                "https://api.bilibili.com/x/player/pagelist?bvid=${PlatformHttp.encode(bvid)}",
                MusicPlatform.BILIBILI.label,
                headers = BILIBILI_DESKTOP_HEADERS,
            ) ?: throw SourceError(502, "哔哩分P接口返回的不是 JSON")
            // code!=0 按真实 code 报（-403/-412 风控、-404 下架、
            // -400 参数错分开），不一律吞成 404 无分P
            bilibiliApiError(pageRoot, "分P接口")?.let { throw it }
            parseBilibiliPagelist(pageRoot).also { BilibiliPagelistCache.put(bvid, it) }
        }
        if (pages.isEmpty()) {
            throw SourceError(404, "哔哩视频不存在或已下架（pagelist 无分P）")
        }
        val target = pages.firstOrNull { it.page == page }
            ?: throw SourceError(404, "哔哩这个视频没有第 $page P（共 ${pages.size} P）")
        // qn/fnval 按用户音质档位：高档位带杜比音频位请求 Hi-Res/杜比节点
        val params = bilibiliPlayParams(quality)
        val playRoot = http.getJsonObject(
            "https://api.bilibili.com/x/player/playurl?bvid=${PlatformHttp.encode(bvid)}" +
                "&cid=${target.cid}&fnval=${params.fnval}&fourk=${params.fourk}&qn=${params.qn}",
            MusicPlatform.BILIBILI.label,
            headers = BILIBILI_DESKTOP_HEADERS,
        ) ?: throw SourceError(502, "哔哩播放接口返回的不是 JSON")
        bilibiliApiError(playRoot, "播放接口")?.let { throw it }
        return parseBilibiliDashAudio(playRoot, quality)
            ?: throw SourceError(404, "哔哩这个视频没有可用的音频流")
    }

    // ---------------------------------------------------------------- 汽水

    private suspend fun resolveQishui(song: Song, quality: AudioQuality): ResolvedPlay {
        val trackId = song.id.trim()
        if (trackId.isEmpty()) throw SourceError(400, "这首歌没有汽水 track id")
        // 登录 cookie 由 PlatformHttp 按白名单注入：https + qishui.com 后缀
        // 才发（api.qishui.com 命中），CDN/网关拿不到；登录后预期回全曲，
        // 时长校验照旧拦试听冒充全曲，不因登录放宽
        val root = http.getJsonObject(
            "https://api.qishui.com/luna/h5/track_v2?track_id=${PlatformHttp.encode(trackId)}" +
                "&aid=386088&device_platform=web&channel=pc_web",
            MusicPlatform.QISHUI.label,
        ) ?: throw SourceError(502, "汽水播放接口返回的不是 JSON")
        return when (val result = parseQishuiTrackPlayer(root, quality, json)) {
            is QishuiPlayResult.Full -> result.resolved
            is QishuiPlayResult.PreviewOnly -> throw SourceError(
                403,
                if (accountStore.account(MusicPlatform.QISHUI).isLoggedIn &&
                    accountStore.credentialUse(MusicPlatform.QISHUI).allowResolve
                ) {
                    "汽水这首已登录仍只有 ${result.previewSeconds} 秒试听" +
                        "（可能需会员，或登录已过期请重新扫码）"
                } else if (accountStore.account(MusicPlatform.QISHUI).isLoggedIn) {
                    "汽水这首只有 ${result.previewSeconds} 秒试听" +
                        "（凭据用途「用于解析」已关，打开后登录态才参与取链）"
                } else {
                    "汽水这首匿名只有 ${result.previewSeconds} 秒试听，完整版需登录汽水账号"
                },
            )
            QishuiPlayResult.Unavailable ->
                throw SourceError(404, "汽水这首取不到播放直链（可能已下架）")
        }
    }

    // ---------------------------------------------------------------- JOOX

    private suspend fun resolveJoox(song: Song, quality: AudioQuality): ResolvedPlay {
        val songId = song.id.trim()
        if (songId.isEmpty()) throw SourceError(400, "这首歌没有 JOOX songid")
        val cookie = accountStore.cookieForPurpose(MusicPlatform.JOOX, CredentialPurpose.RESOLVE)
        val country = jooxCountry(cookie)
        // cookie 由 PlatformHttp 白名单只发 https://api.joox.com（joox.com 后缀），
        // wmid 参数同域；地区受限 code=-2 在解析里明确报错，不装无直链
        val text = http.getText(
            jooxSongInfoUrl(songId, country, CookieHeaders.value(cookie, "wmid")),
            MusicPlatform.JOOX.label,
            headers = JooxSearchProvider.JOOX_HEADERS,
        )
        return parseJooxSongInfo(
            text = text,
            json = json,
            requested = quality,
            country = country,
            loggedIn = accountStore.account(MusicPlatform.JOOX).isLoggedIn &&
                accountStore.credentialUse(MusicPlatform.JOOX).allowResolve,
        )
    }

    private companion object {
        const val QQ_RETCODE_NEED_LOGIN = 104009

        /** 酷狗 wwwapi 对冲延迟：超过它还没出链就并行发 playInfo */
        const val KUGOU_HEDGE_MS = 600L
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

/**
 * vkey 的 guid：每请求随机 10 位数字串（首位非 0）。写死同一个
 * guid 会让所有用户/所有请求在服务端眼里是同一台设备，风控与
 * 限流都按它聚合；随机化后与真实客户端的每会话 guid 同形。
 */
internal fun qqGuid(random: kotlin.random.Random = kotlin.random.Random.Default): String =
    buildString(10) {
        append('1' + random.nextInt(9))
        repeat(9) { append('0' + random.nextInt(10)) }
    }

/**
 * 一次 vkey 请求要齐全部档位：songmid/songtype/filename 三个数组
 * 逐项对应（同一首歌重复 mid、文件名按档位从高到低），服务端在
 * midurlinfo 里逐项回 purl，无权益的档位 purl 为空。
 */
internal fun qqVkeyRequestBody(
    mid: String,
    uin: String,
    musickey: String,
    tiers: List<QqTier>,
    guid: String,
): String = buildJsonObject {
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
            put("guid", guid)
            putJsonArray("songmid") {
                tiers.forEach { add(kotlinx.serialization.json.JsonPrimitive(mid)) }
            }
            putJsonArray("songtype") {
                tiers.forEach { add(kotlinx.serialization.json.JsonPrimitive(0)) }
            }
            put("uin", uin)
            put("loginflag", 1)
            put("platform", "20")
            putJsonArray("filename") {
                tiers.forEach {
                    add(kotlinx.serialization.json.JsonPrimitive(it.filename(mid)))
                }
            }
        })
    })
}.toString()

/** 一档的 vkey 结果：url 为 sip+purl，无权益/无版权时为 null */
internal data class QqVkeyEntry(val tier: QqTier, val url: String?)

/** 一次 vkey 请求的全部档位结果（按请求档位从高到低） */
internal data class QqVkeyBatch(val entries: List<QqVkeyEntry>, val retcode: Int?) {
    /** 最高可用档；全无直链为 null */
    val best: QqVkeyEntry? get() = entries.firstOrNull { it.url != null }
}

/**
 * vkey 响应 → 逐档结果。条目与档位的对应先认条目自带的文件名
 * （filename 字段或 purl 的档位前缀 F000/M800/M500），认不出才
 * 按 midurlinfo 下标对应请求顺序——服务端重排/去重时也不会把
 * 低档链报成高档。sip 取首个可用域名与 purl 拼接。
 */
internal fun parseQqVkey(root: JsonObject, tiers: List<QqTier>): QqVkeyBatch {
    val data = ((root["req_0"] as? JsonObject)?.get("data") as? JsonObject)
        ?: return QqVkeyBatch(
            tiers.map { QqVkeyEntry(it, null) },
            root.int("code"),
        )
    val retcode = data.int("retcode")
    // sip 是可用域名列表：逐个试，首项为空/形态不对不判整批无链
    val sips = ((data["sip"] as? JsonArray)
        ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        .orEmpty())
        .filter { it.isNotBlank() }
    val infos = ((data["midurlinfo"] as? JsonArray)?.mapNotNull { it as? JsonObject })
        .orEmpty()
    val urlByTier = HashMap<QqTier, String>()
    infos.forEachIndexed { index, info ->
        val purl = info.str("purl")?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
        // 拼接结果必须真的是 http(s) 直链：notaurl+purl 这类形态
        // 冒充成功会截走网关/脚本后续通道
        val url = sips.firstNotNullOfOrNull { sip ->
            (sip + purl).takeIf { SourceProtocol.isValidHttpUrl(sip + purl) }
        } ?: return@forEachIndexed
        val named = info.str("filename") ?: purl
        val tier = tiers.firstOrNull { named.startsWith(it.prefix) }
            ?: tiers.getOrNull(index)
            ?: return@forEachIndexed
        // 同档多条只留第一条（服务端优先序）
        if (tier !in urlByTier) urlByTier[tier] = url
    }
    return QqVkeyBatch(
        entries = tiers.map { QqVkeyEntry(it, urlByTier[it]) },
        retcode = retcode,
    )
}

/** 酷狗 playInfo：status=1 且 url 非空才算拿到；付费曲目 status=0/url 空 */
internal fun parseKugouPlayInfo(root: JsonObject): ResolvedPlay? {
    if (root.int("status") != 1) return null
    val url = root.str("url")?.takeIf { SourceProtocol.isValidHttpUrl(it) } ?: return null
    val bitRate = root.int("bitRate") ?: 128
    val https = SourceProtocol.toHttps(url)
    // backup_url 是同流备用 CDN 链，进 backupUrl（主链失败自动切）；
    // 与 fallbackUrl（升级前明文原链、受明文开关管）是两回事，不互相充数。
    // 真实响应（2026-12-13 实测）backup_url 是数组形态，字符串形态
    // 一并认；只按字符串读会把备用链整条丢掉，主链一抖就整首重解析。
    val backupCandidates = (root["backup_url"] as? JsonArray)
        ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        ?: listOfNotNull(root.str("backup_url"))
    val backupHttps = backupCandidates
        .firstOrNull { SourceProtocol.isValidHttpUrl(it) }
        ?.let { SourceProtocol.toHttps(it) }
        ?.takeIf { it != https }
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
        backupUrl = backupHttps,
    )
}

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
                // gear 自带 backup_url 同流备用链（2026-12-13 实测每档都有），
                // 不读则主链 CDN 一抖整首失败重解析
                backupUrl = item.str("backup_url")
                    ?.takeIf { SourceProtocol.isValidHttpUrl(it) && it != url },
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
            backupUrl = chosen.backupUrl,
        ),
    )
}

private data class QishuiGear(
    val url: String,
    val backupUrl: String?,
    val quality: String,
    val bitrate: Long,
)
