package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CredentialPurpose
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.asBit
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** QQ「我在听歌」状态上报：播 QQ 歌时把数字 songId 报给
 * music.richFlag.listening/ListeningMusicReport，QQ 状态据此显示在听什么歌
 * （进度/歌词行由服务端按上报时刻推算，seek 后立刻重报即对齐新落点）。
 * 形态实证（2026-12-23 匿名探活）：空 param 回 data.code=404 param error，
 * 带数字 songId 回 1000 no login，假 method 回 req code=1000——方法与
 * songId 字段成立，只差登录态。失败静默，绝不打扰听歌。 */
@Singleton
class QqListeningReporter @Inject constructor(
    client: okhttp3.OkHttpClient,
    json: Json,
    private val accountStore: com.yieyu.core.network.account.PlatformAccountStore,
) {

    private val http = PlatformHttp(client, json, accountStore)

    /** songmid → 数字 songid 换算缓存，与评论同一口径：一首歌只换一次 */
    private val numericIds = ConcurrentHashMap<String, Long>()

    /** 上报一次当前在听。未登录/非 QQ 歌/拿不到数字 id 直接返回 false，不发请求。 */
    suspend fun report(song: Song): Boolean {
        val cookie = accountStore
            .takeIf { it.account(MusicPlatform.QQ).isLoggedIn }
            ?.cookieForPurpose(MusicPlatform.QQ, CredentialPurpose.POST_COMMENT)
            ?: return false
        val songId = numericSongId(song) ?: return false
        val musickey = com.yieyu.core.network.account.CookieHeaders
            .value(cookie, SensitiveStrings.qqQmKeystField)
            ?: com.yieyu.core.network.account.CookieHeaders
                .value(cookie, SensitiveStrings.qqMusicKeyField)
        val uin = accountStore.extra(MusicPlatform.QQ, "uin")
            ?: com.yieyu.core.network.account.CookieHeaders
                .value(cookie, "uin")?.removePrefix("o")
            ?: "0"
        val text = http.postText(
            SensitiveStrings.u6YQqMusicu,
            MusicPlatform.QQ.label,
            body = qqListeningBody(
                songId = songId,
                uin = uin,
                musickey = musickey,
                guid = java.util.UUID.randomUUID().toString().replace("-", ""),
            ),
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
        )
        val root = PlatformHttp.parseJsonObject(text, Json { ignoreUnknownKeys = true })
        return root?.let { parseQqListeningOk(it) } ?: false
    }

    private suspend fun numericSongId(song: Song): Long? {
        song.platformAltId?.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
        val mid = song.id.trim()
        numericIds[mid]?.let { return it }
        val root = http.getJsonObject(
            SensitiveStrings.cYQqV8PlaySingleSong +
                "?songmid=${PlatformHttp.encode(mid)}&tpl=yqq_song_detail&format=json",
            MusicPlatform.QQ.label,
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
        ) ?: return null
        val numericId = parseQqNumericId(root, mid)?.toLongOrNull() ?: return null
        numericIds[mid] = numericId
        return numericId
    }
}

/** 上报请求体（纯函数单测）：comm 与 QQ 全量搜索同一桌面形态，
 * param 只带实证成立的数字 songId，不猜进度/歌词字段。 */
internal fun qqListeningBody(
    songId: Long,
    uin: String,
    musickey: String?,
    guid: String,
): String = buildJsonObject {
    put("comm", buildJsonObject {
        put("ct", 19)
        put("cv", 2151)
        put("guid", guid)
        put("patch", 118)
        put("psrf_access_token", "")
        put("psrf_qqaccess_token", "")
        put("psrf_qqopenid", "")
        put("psrf_qqunionid", "")
        put("tmeAppID", "qqmusic")
        put("tmeLoginType", listOf(0, 1)[(musickey != null).asBit()])
        put("uin", uin)
        musickey?.let { put(SensitiveStrings.authstField, it) }
    })
    put(SensitiveStrings.qqReq0Field, buildJsonObject {
        put("module", SensitiveStrings.qqListeningModule)
        put("method", SensitiveStrings.qqListeningMethod)
        put("param", buildJsonObject { put("songId", songId) })
    })
}.toString()

/** 上报结果判定：req_0.data.code==0 才算服务端收下，
 * 404 param error / 1000 no login 都如实判失败（调用方静默）。 */
internal fun parseQqListeningOk(root: JsonObject): Boolean {
    val req = root[SensitiveStrings.qqReq0Field] as? JsonObject ?: return false
    val data = req["data"] as? JsonObject ?: return false
    return data.int("code") == 0
}
