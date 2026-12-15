package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.util.ObfuscatedStrings
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.TextScan
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.JsonObject

/** 酷狗官方 Web 播放协议 `wwwapi.kugou.com/play/songinfo`（签名路径）。 */
internal object KugouWwwapi {

    // 盐不明文进 dex：密文与还原见 ObfuscatedStrings（公开协议盐，只抬扒取成本）
    private val WEB_SALT: String get() = ObfuscatedStrings.kugouWebSalt

    /** 歌曲随身带的 alt id → encode_album_audio_id 参数值；不可用返回 null，
     * 调用方降级 playInfo，绝不发空值/占位值去签名。 */
    fun encodeAlbumAudioIdOrNull(raw: String?): String? =
        raw?.trim()?.takeIf {
            it.isNotEmpty() && it != "0" &&
                TextScan.allMatch(it, 1, Int.MAX_VALUE) { char ->
                    TextScan.isAlnum(char) || char == '_' || char == '-'
                }
        }

    /** 签名后的完整 URL。 */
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
            "${SensitiveStrings.kugouEncodeAlbumAudioIdField} 不可用，不发空值请求"
        }
        val params = linkedMapOf(
            "appid" to "1014",
            "clienttime" to clientTimeMs.toString(),
            "clientver" to "20000",
            "dfid" to dfid,
            SensitiveStrings.kugouEncodeAlbumAudioIdField to encodeAlbumAudioId,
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
        return "${SensitiveStrings.wwwapiKugouPlaySonginfo}?$query"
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

/** songinfo 响应解析：`data.play_url` 非空且合法才算拿到；
 * SSA（err_code=30020）/付费无权益时 play_url 为空，返回拒绝码由上层回退 playInfo。 */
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
