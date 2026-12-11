package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DataUsageTest {

    private val dayMs = 86_400_000L

    // 须大于 MAX_DAYS：prune 测试往前记 MAX_DAYS+10 天，
    // 若 today 太小，dayStartMs 会落到 <=0 被 record 当非法丢弃，
    // 测到的就不是淘汰逻辑而是入参校验。
    private val today = 500 * dayMs

    @Test
    fun record_mergesSameKeyAndTracksMetered() {
        var snapshot = DataUsageSnapshot()
        snapshot = DataUsageLogic.record(
            snapshot, today, "netease", DataCategory.PLAYBACK,
            bytes = 1_000L, metered = true,
        )
        snapshot = DataUsageLogic.record(
            snapshot, today, "netease", DataCategory.PLAYBACK,
            bytes = 500L, metered = false,
        )
        snapshot = DataUsageLogic.record(
            snapshot, today, "qq", DataCategory.API,
            bytes = 200L, metered = true,
        )
        assertEquals(2, snapshot.entries.size)
        assertEquals(1_700L, snapshot.totalBytes)
        assertEquals(1_200L, snapshot.totalMeteredBytes)
        val netease = snapshot.entries.single { it.platformKey == "netease" }
        assertEquals(1_500L, netease.bytes)
        assertEquals(1_000L, netease.meteredBytes)
    }

    @Test
    fun record_ignoresNonPositiveBytes() {
        val snapshot = DataUsageLogic.record(
            DataUsageSnapshot(), today, "netease", DataCategory.PLAYBACK,
            bytes = 0L, metered = false,
        )
        assertTrue(snapshot.entries.isEmpty())
    }

    @Test
    fun rangeAndGrouping_dayMonthViews() {
        var snapshot = DataUsageSnapshot()
        // 今天、昨天、40 天前各一笔
        for ((daysAgo, bytes) in listOf(0L to 100L, 1L to 200L, 40L to 400L)) {
            snapshot = DataUsageLogic.record(
                snapshot, today - daysAgo * dayMs, "netease",
                DataCategory.PLAYBACK, bytes = bytes, metered = false,
            )
        }
        val last30Days = DataUsageLogic.inRange(
            snapshot, today - 29 * dayMs, today + dayMs,
        )
        assertEquals(300L, last30Days.sumOf { it.bytes })
        val byDay = DataUsageLogic.byDay(snapshot.entries)
        assertEquals(100L, byDay[today])
        assertEquals(400L, byDay[today - 40 * dayMs])
        val byPlatform = DataUsageLogic.byPlatform(snapshot.entries)
        assertEquals(700L, byPlatform.single().bytes)
        assertEquals(
            700L,
            DataUsageLogic.byCategory(snapshot.entries)[DataCategory.PLAYBACK],
        )
    }

    @Test
    fun savedEstimate_onlyWhenActuallyCapped() {
        // FLAC(900k) 封顶到 128k：实测 128 字节对应原档约 900 字节
        val saved = DataUsageLogic.savedEstimate(
            cappedBytes = 128L,
            userQuality = AudioQuality.FLAC,
            cappedQuality = AudioQuality.STANDARD,
        )
        assertEquals(128L * (900 - 128) / 128, saved)
        // 原档不高于封顶：没真正封顶，节省为 0，不编数
        assertEquals(
            0L,
            DataUsageLogic.savedEstimate(
                cappedBytes = 1_000L,
                userQuality = AudioQuality.STANDARD,
                cappedQuality = AudioQuality.HIGH,
            ),
        )
        assertEquals(
            0L,
            DataUsageLogic.savedEstimate(
                cappedBytes = 0L,
                userQuality = AudioQuality.FLAC,
                cappedQuality = AudioQuality.STANDARD,
            ),
        )
    }

    @Test
    fun hostClassification() {
        assertEquals(
            "netease",
            DataUsageLogic.platformKeyForHost("m701.music.126.net"),
        )
        assertEquals(
            "netease",
            DataUsageLogic.platformKeyForHost("interface.music.163.com"),
        )
        assertEquals("qq", DataUsageLogic.platformKeyForHost("y.qq.com"))
        assertEquals("qq", DataUsageLogic.platformKeyForHost("is1-ssl.mzstatic.com.qpic.cn"))
        assertEquals("kugou", DataUsageLogic.platformKeyForHost("www.kugou.com"))
        assertEquals("kuwo", DataUsageLogic.platformKeyForHost("sycdn.kuwo.cn"))
        assertEquals(
            "bilibili",
            DataUsageLogic.platformKeyForHost("upos-sz-mirrorcos.bilivideo.com"),
        )
        assertEquals("joox", DataUsageLogic.platformKeyForHost("api.joox.com"))
        assertEquals(
            "fanqie",
            DataUsageLogic.platformKeyForHost("music-share.novelfm.com"),
        )
        // 解析网关等认不出的域名如实归其他，不硬猜
        assertEquals(
            DataUsageLogic.OTHER_PLATFORM,
            DataUsageLogic.platformKeyForHost("gateway.example.com"),
        )
        assertEquals(
            DataUsageLogic.OTHER_PLATFORM,
            DataUsageLogic.platformKeyForHost(null),
        )
    }

    @Test
    fun sanitize_mergesAndClamps() {
        val dirty = DataUsageSnapshot(
            entries = listOf(
                DataUsageEntry(today, "netease", DataCategory.API, bytes = 100L,
                    meteredBytes = 999L),
                DataUsageEntry(today, "netease", DataCategory.API, bytes = 50L,
                    meteredBytes = 10L),
                DataUsageEntry(0L, "qq", DataCategory.API, bytes = 100L),
                DataUsageEntry(today, "", DataCategory.API, bytes = 10L),
            ),
        )
        val clean = DataUsageLogic.sanitize(dirty)
        assertEquals(2, clean.entries.size)
        val netease = clean.entries.single { it.platformKey == "netease" }
        assertEquals(150L, netease.bytes)
        assertTrue(netease.meteredBytes <= netease.bytes)
        assertTrue(clean.entries.any { it.platformKey == DataUsageLogic.OTHER_PLATFORM })
    }

    @Test
    fun prune_keepsAtMostMaxDays() {
        var snapshot = DataUsageSnapshot()
        for (daysAgo in 0 until DataUsageSnapshot.MAX_DAYS + 10) {
            snapshot = DataUsageLogic.record(
                snapshot, today - daysAgo * dayMs, "netease",
                DataCategory.API, bytes = 1L, metered = false,
            )
        }
        val days = snapshot.entries.map { it.dayStartMs }.distinct()
        assertEquals(DataUsageSnapshot.MAX_DAYS, days.size)
        assertTrue(days.contains(today))
    }

    @Test
    fun codec_roundTripsAndDropsDirtyLines() {
        var snapshot = DataUsageSnapshot()
        snapshot = DataUsageLogic.record(
            snapshot, today, "netease", DataCategory.PLAYBACK,
            bytes = 2_000L, metered = true, savedBytesEstimate = 300L,
        )
        snapshot = DataUsageLogic.record(
            snapshot, today - dayMs, "qq", DataCategory.API,
            bytes = 500L, metered = false,
        )
        val decoded = DataUsageCodec.decode(DataUsageCodec.encode(snapshot))
        assertEquals(snapshot.totalBytes, decoded.totalBytes)
        assertEquals(snapshot.totalMeteredBytes, decoded.totalMeteredBytes)
        assertEquals(
            snapshot.totalSavedBytesEstimate,
            decoded.totalSavedBytesEstimate,
        )
        assertEquals(2, decoded.entries.size)

        // 脏备份：坏平台键（含路径/大写注入）、未知类别、坏数字整行丢弃，
        // 合法行照常进账；空/空文本回空快照
        val dirty = DataUsageCodec.decode(
            listOf(
                "$today,netease,PLAYBACK,100,40,0",
                "$today,../../etc,PLAYBACK,999,999,0",
                "$today,qq,NOPE,999,0,0",
                "不是数字,qq,API,999,0,0",
                "$today,qq,API,-5,0,0",
            ).joinToString("\n"),
        )
        assertEquals(1, dirty.entries.size)
        assertEquals(100L, dirty.totalBytes)
        assertEquals(40L, dirty.totalMeteredBytes)
        assertTrue(DataUsageCodec.decode(null).entries.isEmpty())
        assertTrue(DataUsageCodec.decode("").entries.isEmpty())
        assertEquals("", DataUsageCodec.encode(DataUsageSnapshot()))
    }
}
