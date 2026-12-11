package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.isLocalFile
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * 歌单分享码：把自建歌单编码成一段可复制/可扫码的文本，本地生成、
 * 本地解析，不经过任何服务器。
 *
 * 格式：`YIEYU-PL1:` + base64url(deflate(明文))，明文是行式结构：
 * ```
 * 歌单名
 * 平台代码<TAB>歌曲id<TAB>歌名<TAB>歌手<TAB>专辑<TAB>时长ms<TAB>歌手id<TAB>专辑id
 * ...
 * #CRC32十六进制
 * ```
 * 设计取舍（都写在明处）：
 * - 只带歌曲**引用**（平台+id+歌名/歌手/时长），不带封面 URL（太长，
 *   二维码装不下）和播放直链（直链有寿命、禁止分发）。导入后封面
 *   为空，播放时按平台+id 解析；原平台播不了走既有跨平台换源，
 *   实际来源界面如实标注（UrlResolver.sourceSwitchNote）。
 * - 本地文件歌曲不进分享码（id 是本机 Uri，别人拿了也播不了），
 *   编码时跳过并计数，UI 如实告诉用户跳过了几首。
 * - 校验和防截断/改字：粘贴时少复制一截会被拒绝，而不是导入半个歌单。
 * - base64url 手写实现：java.util.Base64 在 Android 要 API 26+，
 *   本项目 minSdk 24；手写 40 行换全版本可用，且可单测。
 * - 二维码容量有限：[QR_MAX_CHARS] 以上只给文本码，UI 明说装不下，
 *   不生成扫不出的密密麻麻二维码假装能扫。
 */
object PlaylistShareCodec {

    const val PREFIX = "YIEYU-PL1:"

    /** 二维码可承载的分享码长度上限（再长模块太密、手机扫不出） */
    const val QR_MAX_CHARS = 1800

    /** 解码防御上限：分享码来自剪贴板/图片，什么都可能贴进来 */
    const val MAX_SONGS = 5_000
    private const val MAX_CODE_CHARS = 2_000_000
    private const val MAX_INFLATED_BYTES = 4 * 1024 * 1024
    private const val MAX_FIELD_CHARS = 512

    data class Encoded(
        val code: String,
        /** 实际进码的歌曲数 */
        val songCount: Int,
        /** 跳过的本地文件歌曲数（别人播不了，不进码） */
        val skippedLocalCount: Int,
    ) {
        /** 这个码能不能做成可扫的二维码 */
        val fitsQr: Boolean get() = code.length <= QR_MAX_CHARS
    }

    data class Decoded(
        val name: String,
        val songs: List<Song>,
        /** 码里有但没认出来的行数（未知平台/字段残缺），如实报给用户 */
        val skippedCount: Int,
    )

    // 平台单字符代码：写死映射而不是用 ordinal，枚举顺序以后调整不破旧码
    private val platformCodes: Map<MusicPlatform, Char> = mapOf(
        MusicPlatform.NETEASE to 'n',
        MusicPlatform.QQ to 'q',
        MusicPlatform.KUGOU to 'g',
        MusicPlatform.KUWO to 'w',
        MusicPlatform.JOOX to 'j',
        MusicPlatform.FANQIE to 'f',
        MusicPlatform.QISHUI to 's',
        MusicPlatform.BILIBILI to 'b',
    )
    private val codePlatforms: Map<Char, MusicPlatform> =
        platformCodes.entries.associate { (platform, code) -> code to platform }

    fun encode(playlist: UserPlaylist): Encoded {
        val shareable = playlist.songs.filterNot { it.isLocalFile() }
        val skippedLocal = playlist.songs.size - shareable.size
        val body = buildString {
            append(sanitizeField(playlist.name).ifBlank { "分享的歌单" })
            for (song in shareable) {
                append('\n')
                append(platformCodes[song.source] ?: 'n')
                append('\t').append(sanitizeField(song.id))
                append('\t').append(sanitizeField(song.title))
                append('\t').append(sanitizeField(song.artist))
                append('\t').append(sanitizeField(song.album.orEmpty()))
                append('\t').append(song.durationMs.coerceAtLeast(0L))
                append('\t').append(sanitizeField(song.artistId.orEmpty()))
                append('\t').append(sanitizeField(song.albumId.orEmpty()))
            }
        }
        val crc = CRC32().apply { update(body.toByteArray(Charsets.UTF_8)) }.value
        val plain = "$body\n#${crc.toString(16)}"
        val compressed = deflate(plain.toByteArray(Charsets.UTF_8))
        return Encoded(
            code = PREFIX + base64UrlEncode(compressed),
            songCount = shareable.size,
            skippedLocalCount = skippedLocal,
        )
    }

    /**
     * 从任意文本里找分享码并解码（分享文案里夹着码也能认）。
     * 不是分享码/校验不过/结构残缺返回 null，调用方据此走其他导入路径。
     */
    fun decode(text: String): Decoded? {
        val start = text.indexOf(PREFIX)
        if (start < 0) return null
        val payload = text.substring(start + PREFIX.length)
            .takeWhile { it.isLetterOrDigit() || it == '-' || it == '_' }
        if (payload.isEmpty() || payload.length > MAX_CODE_CHARS) return null
        val compressed = base64UrlDecode(payload) ?: return null
        val plainBytes = inflate(compressed) ?: return null
        val plain = plainBytes.toString(Charsets.UTF_8)
        val lines = plain.split('\n')
        if (lines.size < 2) return null
        val crcLine = lines.last()
        if (!crcLine.startsWith("#")) return null
        val expectedCrc = crcLine.drop(1).toLongOrNull(16) ?: return null
        val body = lines.dropLast(1).joinToString("\n")
        val actualCrc = CRC32().apply { update(body.toByteArray(Charsets.UTF_8)) }.value
        if (actualCrc != expectedCrc) return null

        val bodyLines = body.split('\n')
        val name = bodyLines.firstOrNull()?.trim()?.take(MAX_FIELD_CHARS)
            ?.takeIf { it.isNotBlank() } ?: "分享的歌单"
        val songs = mutableListOf<Song>()
        var skipped = 0
        for (line in bodyLines.drop(1)) {
            if (songs.size >= MAX_SONGS) {
                skipped++
                continue
            }
            val song = parseSongLine(line)
            if (song == null) skipped++ else songs += song
        }
        if (songs.isEmpty()) return null
        // 同平台同 id 去重（码里重复不该导入两份）
        val deduped = songs.distinctBy { "${it.source.name}|${it.id}" }
        return Decoded(
            name = name,
            songs = deduped,
            skippedCount = skipped + (songs.size - deduped.size),
        )
    }

    /** 文本里是否含分享码（导入页据此决定走哪条路，不必先全量解码） */
    fun containsCode(text: String): Boolean = text.contains(PREFIX)

    private fun parseSongLine(line: String): Song? {
        val fields = line.split('\t')
        if (fields.size < 4) return null
        val platform = fields[0].singleOrNull()?.let { codePlatforms[it] } ?: return null
        val id = fields[1].trim().take(MAX_FIELD_CHARS).takeIf { it.isNotBlank() } ?: return null
        val title = fields[2].trim().take(MAX_FIELD_CHARS).takeIf { it.isNotBlank() } ?: return null
        return Song(
            id = id,
            title = title,
            artist = fields[3].trim().take(MAX_FIELD_CHARS),
            album = fields.getOrNull(4)?.trim()?.take(MAX_FIELD_CHARS)?.takeIf { it.isNotBlank() },
            durationMs = fields.getOrNull(5)?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
            artistId = fields.getOrNull(6)?.trim()?.take(MAX_FIELD_CHARS)?.takeIf { it.isNotBlank() },
            albumId = fields.getOrNull(7)?.trim()?.take(MAX_FIELD_CHARS)?.takeIf { it.isNotBlank() },
            source = platform,
        )
    }

    /** 字段里的分隔符/换行会破坏行式结构，编码时统一换成空格 */
    private fun sanitizeField(value: String): String =
        value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
            .trim().take(MAX_FIELD_CHARS)

    // ------------------------------------------------------------ 压缩

    private fun deflate(bytes: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        return try {
            deflater.setInput(bytes)
            deflater.finish()
            val out = ByteArrayOutputStream(bytes.size / 2 + 64)
            val buffer = ByteArray(8192)
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                if (count <= 0) break
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflate(bytes: ByteArray): ByteArray? {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(bytes)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count <= 0) {
                    // 需要更多输入却没有了 = 数据截断；字典引用同理拒绝
                    if (inflater.needsInput() || inflater.needsDictionary()) return null
                    break
                }
                out.write(buffer, 0, count)
                // 解压炸弹防御：分享码不该解出几十 MB
                if (out.size() > MAX_INFLATED_BYTES) return null
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    // ------------------------------------------------------------ base64url

    private const val ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private fun base64UrlEncode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i + 3 <= bytes.size) {
            val n = (bytes[i].toInt() and 0xFF shl 16) or
                (bytes[i + 1].toInt() and 0xFF shl 8) or
                (bytes[i + 2].toInt() and 0xFF)
            out.append(ALPHABET[n shr 18 and 0x3F])
            out.append(ALPHABET[n shr 12 and 0x3F])
            out.append(ALPHABET[n shr 6 and 0x3F])
            out.append(ALPHABET[n and 0x3F])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val n = bytes[i].toInt() and 0xFF shl 16
                out.append(ALPHABET[n shr 18 and 0x3F])
                out.append(ALPHABET[n shr 12 and 0x3F])
            }
            2 -> {
                val n = (bytes[i].toInt() and 0xFF shl 16) or
                    (bytes[i + 1].toInt() and 0xFF shl 8)
                out.append(ALPHABET[n shr 18 and 0x3F])
                out.append(ALPHABET[n shr 12 and 0x3F])
                out.append(ALPHABET[n shr 6 and 0x3F])
            }
        }
        return out.toString()
    }

    private fun base64UrlDecode(text: String): ByteArray? {
        // 无填充 base64 长度 mod 4 == 1 是不可能的形态，直接拒绝
        if (text.length % 4 == 1) return null
        val out = ByteArrayOutputStream(text.length * 3 / 4 + 3)
        var accumulator = 0
        var bits = 0
        for (char in text) {
            val value = ALPHABET.indexOf(char)
            if (value < 0) return null
            accumulator = (accumulator shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write(accumulator shr bits and 0xFF)
            }
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }
}
