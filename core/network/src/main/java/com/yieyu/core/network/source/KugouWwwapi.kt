package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.util.ObfuscatedStrings
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.JsonObject

/**
 * 酷狗官方 Web 播放协议 `wwwapi.kugou.com/play/songinfo`（签名路径）。
 *
 * 用途：登录（尤其 VIP）账号的出链——高音质档优先走它，标准档
 * 付费曲目（playInfo 回「需要付费」）也靠它按权益出链。m 端
 * playInfo 匿名只有 128k、付费曲目直接「需要付费」；Web 端
 * songinfo 带用户自己的 cookie + token/userid/dfid 参数时，
 * 服务端按账号权益给 play_url
 * （320k/无损以曲目与权益为准，实际码率如实回报，不冒充）。
 *
 * 签名（公开 Web 协议，与扫码登录同一 Web 盐）：参数按 key 排序拼
 * `k=v`，前后夹盐后 MD5 大写。盐是酷狗 Web 客户端的公开签名盐
 * （非用户凭据、非他人 API key）；token/userid/dfid 只从本机加密
 * 存储读、只发往 wwwapi.kugou.com（https + [PlatformHttp] 的
 * kugou.com 后缀白名单逐跳重判 cookie，绝不发解析网关/CDN）。
 *
 * 实测（2026-12-11 匿名）：签名请求得到结构化 JSON，但回
 * status=0、err_code=30020（SSA 风控验证，data 只有 SSA-CODE/
 * SSA-HMID/privilege/is_publish，无 play_url）——匿名无 dfid 指纹
 * 时过不了，这是服务端风控而非签名错误（错签名对照组同样 30020，
 * appid 换 1001 则回 20010 参数拒绝）。因此本路径只在已登录时走
 * （跳转登录的官方页面 cookie 里带 dfid），与 playInfo 互为回退；
 * 付费曲目无权益时如实报错，不绕付费墙、不伪造指纹过 SSA。
 * VIP 账号出链（含数字 album_audio_id 作 encode 参数）待真机验证。
 */
internal object KugouWwwapi {

    // 盐不明文进 dex：密文与还原见 ObfuscatedStrings（公开协议盐，只抬扒取成本）
    private val WEB_SALT: String get() = ObfuscatedStrings.kugouWebSalt

    /**
     * 歌曲随身带的 alt id → encode_album_audio_id 参数值；不可用
     * 返回 null，调用方降级 playInfo，绝不发空值/占位值去签名。
     *
     * 来源核查（2026-12-12）：搜索（mobilecdn）与歌单导入给的是
     * 数字 album_audio_id，随歌存为 platformAltId；Web 端同名字段
     * 的编码形态（encode_album_audio_id）是字母数字串。两种形态
     * 都原样透传由服务端判定——本机不做编解码猜测；但空串、
     * "0" 占位、带空白/符号的脏数据（老数据/跨平台串填）一律
     * 判不可用，不让它冒充 id 发出去换一个无意义的风控拒绝。
     */
    fun encodeAlbumAudioIdOrNull(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it != "0" && ID_SHAPE.matches(it) }

    private val ID_SHAPE = Regex("[0-9A-Za-z_-]+")

    /**
     * 签名后的完整 URL。[encodeAlbumAudioId] 须先经
     * [encodeAlbumAudioIdOrNull] 校验（空/占位值在此直接拒绝，
     * 不拼出一个注定被服务端打回的签名请求）；[dfid]/[token]/
     * [userid] 来自用户自己的登录 cookie，缺失时 dfid="-"、
     * token=""、userid="0"（与 Web 端匿名形态一致，服务端据此判权益）。
     */
    fun signedUrl(
        encodeAlbumAudioId: String,
        dfid: String,
        token: String,
        userid: String,
        clientTimeMs: Long = System.currentTimeMillis(),
        mid: String = md5Hex(UUID.randomUUID().toString()),
        uuid: String = md5Hex(UUID.randomUUID().toString()),
    ): String {
        require(encodeAlbumAudioIdOrNull(encodeAlbumAudioId) == encodeAlbumAudioId) {
            "encode_album_audio_id 不可用，不发空值请求"
        }
        val params = linkedMapOf(
            "appid" to "1014",
            "clienttime" to clientTimeMs.toString(),
            "clientver" to "20000",
            "dfid" to dfid,
            "encode_album_audio_id" to encodeAlbumAudioId,
            "mid" to mid,
            "platid" to "4",
            "srcappid" to "2919",
            "token" to token,
            "userid" to userid,
            "uuid" to uuid,
        )
        val signature = md5Hex(
            WEB_SALT + params.entries.sortedBy { it.key }
                .joinToString("") { "${it.key}=${it.value}" } + WEB_SALT,
        ).uppercase()
        val query = (params + ("signature" to signature)).entries.joinToString("&") {
            "${it.key}=${PlatformHttp.encode(it.value)}"
        }
        return "https://wwwapi.kugou.com/play/songinfo?$query"
    }

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
}

/** songinfo 解析结果：拿到直链，或服务端拒绝的 err_code（供回退后如实报错） */
internal data class KugouSongInfoResult(
    val resolved: ResolvedPlay?,
    val errCode: Int?,
)

/**
 * songinfo 响应解析：`data.play_url` 非空且合法才算拿到；
 * SSA（err_code=30020）/付费无权益时 play_url 为空，返回拒绝码
 * 由上层回退 playInfo。试听流（timelength 明显短于曲目时长）
 * 绝不冒充全曲，同样按拒绝处理。
 */
internal fun parseKugouSongInfo(
    root: JsonObject,
    expectedDurationMs: Long,
): KugouSongInfoResult {
    val errCode = root.int("err_code") ?: root.int("errcode") ?: root.int("error_code")
    val data = root["data"] as? JsonObject
        ?: return KugouSongInfoResult(null, errCode)
    val url = (data.str("play_url") ?: data.str("play_backup_url"))
        ?.takeIf { SourceProtocol.isValidHttpUrl(it) }
        ?: return KugouSongInfoResult(null, errCode)
    // timelength 单位毫秒；明显短于全曲的是试听，不冒充
    val timeLengthMs = data.long("timelength") ?: 0L
    if (expectedDurationMs > 0 && timeLengthMs > 0 &&
        timeLengthMs < expectedDurationMs * 9 / 10
    ) {
        return KugouSongInfoResult(null, errCode)
    }
    val bitRate = data.int("bitrate") ?: 0
    val https = SourceProtocol.toHttps(url)
    return KugouSongInfoResult(
        resolved = ResolvedPlay(
            url = https,
            quality = when {
                url.substringBefore('?').endsWith(".flac", ignoreCase = true) ->
                    AudioQuality.FLAC
                bitRate >= 900 -> AudioQuality.FLAC
                bitRate >= 256 -> AudioQuality.HIGH
                else -> AudioQuality.STANDARD
            },
            expiresAtMs = null,
            encrypted = false,
            fallbackUrl = url.takeIf { it != https },
        ),
        errCode = errCode,
    )
}
