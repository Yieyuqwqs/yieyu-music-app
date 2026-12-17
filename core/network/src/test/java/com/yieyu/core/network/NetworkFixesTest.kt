package com.yieyu.core.network

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.network.download.DownloadRules
import com.yieyu.core.network.library.LibraryCodec
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.toDomain
import com.yieyu.core.network.source.SourceProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-11 网络层 Bug 修复的回归测试：只测纯逻辑（expi/TTL 归一、minQuality 梯子、复合键、
 * 文件名、实际音质透传）。 */
class NetworkFixesTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = "歌$id", artist = "歌手", source = source)

    // ---------------------------------------------------------- expi / TTL

    @Test
    fun expi_durationSecondsIsRelativeToNow() {
        val now = 1_700_000_000_000L
        assertEquals(now + 540_000L, SourceProtocol.expiresAtFromExpi(540L, now))
    }

    @Test
    fun expi_epochSecondsAndMillisAreAbsolute() {
        val now = 1_700_000_000_000L
        assertEquals(now + 60_000L, SourceProtocol.expiresAtFromExpi(now / 1000 + 60, now))
        assertEquals(now + 60_000L, SourceProtocol.expiresAtFromExpi(now + 60_000L, now))
    }

    @Test
    fun expi_expiredOrAbsurdValuesAreClamped() {
        val now = 1_700_000_000_000L
        assertNull(SourceProtocol.expiresAtFromExpi(0L, now))
        assertNull(SourceProtocol.expiresAtFromExpi(-5L, now))
        // 已经过期的 epoch 当没有过期信息
        assertNull(SourceProtocol.expiresAtFromExpi(now / 1000 - 10, now))
        // 天文数字钳到 7 天上限，不能让缓存永不过期
        val clamped = SourceProtocol.expiresAtFromExpi(Long.MAX_VALUE / 2, now)!!
        assertTrue(clamped <= now + 7L * 24 * 60 * 60 * 1000)
    }

    @Test
    fun ttl_isClampedAndNeverOverflows() {
        val now = 1_700_000_000_000L
        assertEquals(now + 540_000L, SourceProtocol.expiresAtFromTtlSeconds(540L, now))
        assertNull(SourceProtocol.expiresAtFromTtlSeconds(0L, now))
        val clamped = SourceProtocol.expiresAtFromTtlSeconds(Long.MAX_VALUE, now)!!
        assertTrue(clamped > now)
        assertTrue(clamped <= now + 7L * 24 * 60 * 60 * 1000)
    }

    // ---------------------------------------------------------- minQuality

    @Test
    fun ladder_neverDowngradesBelowMinQuality() {
        assertEquals(
            listOf(AudioQuality.MASTER, AudioQuality.FLAC_24BIT, AudioQuality.FLAC),
            SourceProtocol.ladder(AudioQuality.MASTER, AudioQuality.FLAC),
        )
        // 请求低于下限时从下限开始
        assertEquals(
            listOf(AudioQuality.HIGH),
            SourceProtocol.ladder(AudioQuality.STANDARD, AudioQuality.HIGH),
        )
        assertEquals(
            listOf(AudioQuality.HIGH, AudioQuality.STANDARD),
            SourceProtocol.ladder(AudioQuality.HIGH, null),
        )
        // 金标原样：全档逐档试到 128k
        assertEquals(
            listOf(AudioQuality.MASTER, AudioQuality.FLAC_24BIT, AudioQuality.FLAC, AudioQuality.HIGH, AudioQuality.STANDARD),
            SourceProtocol.ladder(AudioQuality.MASTER, null),
        )
        assertEquals(
            listOf(AudioQuality.FLAC_24BIT, AudioQuality.FLAC, AudioQuality.HIGH, AudioQuality.STANDARD),
            SourceProtocol.ladder(AudioQuality.FLAC_24BIT, null),
        )
        assertEquals(AudioQuality.FLAC, SourceProtocol.minQualityOf("flac"))
        assertNull(SourceProtocol.minQualityOf(""))
        assertNull(SourceProtocol.minQualityOf("nonsense"))
    }

    // ---------------------------------------------------------- 地址归一

    @Test
    fun normalizeBase_rejectsUserinfoAndPublicLookalikeHosts() {
        assertEquals("", SourceProtocol.normalizeBase("https://trusted.example@evil.example"))
        // 192.168.evil.com 是公网域名，不能因为前缀像内网就降级成 http
        assertEquals("https://192.168.evil.com", SourceProtocol.normalizeBase("192.168.evil.com"))
        assertEquals("http://192.168.1.10:1101", SourceProtocol.normalizeBase("192.168.1.10:1101"))
        assertEquals("http://localhost:1101", SourceProtocol.normalizeBase("localhost:1101"))
        // query/fragment 不属于服务地址
        assertEquals("https://c.example", SourceProtocol.normalizeBase("https://c.example/?key=secret#x"))
        assertEquals("", SourceProtocol.normalizeBase("https://c.example:99999"))
    }

    @Test
    fun isValidHttpUrl_rejectsNonHttpSchemes() {
        assertTrue(SourceProtocol.isValidHttpUrl("https://m8.music.126.net/a.mp3"))
        assertFalse(SourceProtocol.isValidHttpUrl("file:///etc/passwd"))
        assertFalse(SourceProtocol.isValidHttpUrl("javascript:alert(1)"))
        assertFalse(SourceProtocol.isValidHttpUrl("https://user@host/a.mp3"))
        assertFalse(SourceProtocol.isValidHttpUrl(null))
    }

    @Test
    fun qualityOf_recognizesApiValues() {
        assertEquals(AudioQuality.HIGH, SourceProtocol.qualityOf("exhigh", AudioQuality.STANDARD))
        assertEquals(AudioQuality.MASTER, SourceProtocol.qualityOf("jymaster", AudioQuality.STANDARD))
        assertEquals(AudioQuality.FLAC, SourceProtocol.qualityOf("lossless", AudioQuality.STANDARD))
    }

    // ---------------------------------------------------------- 实际音质透传

    @Test
    fun playUrl_actualQualityWinsOverRequested() {
        val entity = PlayUrlResponseEntity(
            code = 0,
            url = "https://m8.music.126.net/a.mp3",
            quality = "standard",
        )
        assertEquals(AudioQuality.STANDARD, entity.toDomain(AudioQuality.FLAC).quality)
        // 没回报实际音质时才用请求档位
        val unknown = entity.copy(quality = null)
        assertEquals(AudioQuality.FLAC, unknown.toDomain(AudioQuality.FLAC).quality)
    }

    // ---------------------------------------------------------- 复合键

    @Test
    fun library_sameIdDifferentPlatformsCoexist() {
        val netease = song("42", MusicPlatform.NETEASE)
        val qq = song("42", MusicPlatform.QQ)
        val snapshot = LibraryCodec.sanitize(
            LibrarySnapshot(
                favorites = listOf(netease, qq),
                recents = listOf(PlayRecord(netease, 100L), PlayRecord(qq, 200L)),
                playlists = listOf(
                    UserPlaylist("p1", "单", 0L, songs = listOf(netease, qq)),
                ),
            ),
        )
        assertEquals(2, snapshot.favorites.size)
        assertEquals(2, snapshot.recents.size)
        assertEquals(2, snapshot.playlists[0].songs.size)

        // 取消收藏网易云那首，不误伤 QQ 那首
        val toggled = LibraryCodec.toggleFavorite(snapshot.favorites, netease)
        assertEquals(listOf(qq), toggled)

        // 按复合键从歌单移除，只删对应平台
        val removed = LibraryCodec.removeFromPlaylist(
            snapshot.playlists, "p1", "42", MusicPlatform.QQ, 300L,
        )
        assertEquals(listOf(netease), removed[0].songs)
    }

    @Test
    fun library_decodeOrNull_rejectsFutureVersion() {
        assertNull(LibraryCodec.decodeOrNull("""{"version":99,"favorites":[]}"""))
        assertNull(LibraryCodec.decodeOrNull("not json"))
        assertEquals(LibrarySnapshot(), LibraryCodec.decodeOrNull(null))
    }

    // ---------------------------------------------------------- 下载文件名/任务键

    @Test
    fun download_taskIdAndFileNameIncludePlatformAndQuality() {
        val netease = song("42", MusicPlatform.NETEASE)
        val qq = song("42", MusicPlatform.QQ)
        assertTrue(
            DownloadRules.taskId(netease, AudioQuality.HIGH) !=
                DownloadRules.taskId(qq, AudioQuality.HIGH),
        )
        val high = DownloadRules.fileName(netease, AudioQuality.HIGH, "https://x/a.mp3")
        val flac = DownloadRules.fileName(netease, AudioQuality.FLAC, "https://x/a.flac")
        val qqFile = DownloadRules.fileName(qq, AudioQuality.HIGH, "https://x/a.mp3")
        assertTrue(high != flac)
        assertTrue(high != qqFile)
        assertTrue(high.endsWith(".mp3"))
        assertTrue(flac.endsWith(".flac"))
    }

    @Test
    fun sanitize_reservedNamesAndEdgeDots() {
        assertEquals("CON_", DownloadRules.sanitize("CON"))
        assertEquals("歌名", DownloadRules.sanitize("...歌名..."))
        assertFalse(DownloadRules.sanitize("歌\u200B名").contains('\u200B'))
    }
}
