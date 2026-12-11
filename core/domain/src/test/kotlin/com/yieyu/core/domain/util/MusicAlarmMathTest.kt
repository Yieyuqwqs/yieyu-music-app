package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertNull
import org.junit.Test

class MusicAlarmMathTest {

    @Test
    fun oneShot_todayIfFutureElseTomorrow() {
        // 现在 06:30，闹钟 07:00 -> 今天
        assertEquals(
            0,
            MusicAlarmMath.nextTriggerDaysAhead(6 * 60 + 30, 3, 7, 0, 0),
        )
        // 现在 07:30，闹钟 07:00 -> 明天
        assertEquals(
            1,
            MusicAlarmMath.nextTriggerDaysAhead(7 * 60 + 30, 3, 7, 0, 0),
        )
    }

    @Test
    fun repeat_weekdayMaskSkipsWeekend() {
        val weekdays = 0b0011111 // bit0=周一 … bit4=周五
        // 周五 08:00 设工作日 07:00 -> 下周一（3 天后）
        assertEquals(
            3,
            MusicAlarmMath.nextTriggerDaysAhead(8 * 60, 5, 7, 0, weekdays),
        )
        // 周五 06:00 设工作日 07:00 -> 今天
        assertEquals(
            0,
            MusicAlarmMath.nextTriggerDaysAhead(6 * 60, 5, 7, 0, weekdays),
        )
        // 周日设周日闹钟且已过 -> 7 天后
        val sunday = 1 shl 6
        assertEquals(
            7,
            MusicAlarmMath.nextTriggerDaysAhead(8 * 60, 7, 7, 0, sunday),
        )
    }

    @Test
    fun exact_sameMinuteAlreadyPassedGoesTomorrow() {
        assertEquals(
            1,
            MusicAlarmMath.nextTriggerDaysAheadExact(7 * 60, 30, 3, 7, 0, 0),
        )
    }

    @Test
    fun fadeFactor_smoothstepBounds() {
        assertEquals(0f, MusicAlarmMath.fadeFactor(0L, 60_000L))
        assertEquals(1f, MusicAlarmMath.fadeFactor(60_000L, 60_000L))
        assertEquals(1f, MusicAlarmMath.fadeFactor(90_000L, 60_000L))
        assertEquals(1f, MusicAlarmMath.fadeFactor(0L, 0L))
        val quarter = MusicAlarmMath.fadeFactor(15_000L, 60_000L)
        val half = MusicAlarmMath.fadeFactor(30_000L, 60_000L)
        // smoothstep：四分之一时小于线性 0.25，一半时正好 0.5
        assertTrue(quarter < 0.25f)
        assertEquals(0.5f, half, 0.001f)
    }

    @Test
    fun repeatLabel_humanReadable() {
        assertEquals("仅一次", MusicAlarmMath.repeatLabel(0))
        assertEquals("每天", MusicAlarmMath.repeatLabel(0b1111111))
        assertEquals("工作日", MusicAlarmMath.repeatLabel(0b0011111))
        assertEquals("周末", MusicAlarmMath.repeatLabel(0b1100000))
        assertEquals("周一、周三", MusicAlarmMath.repeatLabel(0b0000101))
    }

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = "歌$id", artist = "歌手", source = source)

    @Test
    fun alarmQueue_designatedSongFirstWithCurrentQueueAsFallbackTail() {
        val current = listOf(song("a"), song("b"))
        val plan = MusicAlarmMath.resolveAlarmQueue(
            kind = MusicAlarmMath.AlarmSourceKind.SONG,
            designatedSong = song("b"),
            playlistSongs = emptyList(),
            playlistName = null,
            currentQueue = current,
            currentIndex = 1,
        )
        // 指定曲排首、当前队列去重作回退尾巴，指定曲失效时能跳到下一首
        assertEquals(listOf("b", "a"), plan.queue.map { it.id })
        assertEquals(0, plan.startIndex)
        assertNull(plan.fallbackNote)
    }

    @Test
    fun alarmQueue_invalidDesignatedFallsBackWithNote() {
        val current = listOf(song("a"), song("b"))
        val plan = MusicAlarmMath.resolveAlarmQueue(
            kind = MusicAlarmMath.AlarmSourceKind.SONG,
            designatedSong = song("").copy(title = ""),
            playlistSongs = emptyList(),
            playlistName = null,
            currentQueue = current,
            currentIndex = 1,
        )
        assertEquals(current, plan.queue)
        assertEquals(1, plan.startIndex)
        assertTrue(plan.fallbackNote!!.contains("失效"))
    }

    @Test
    fun alarmQueue_playlistAndDeletedPlaylistFallback() {
        val playlist = listOf(song("p1"), song("p2"))
        val ok = MusicAlarmMath.resolveAlarmQueue(
            MusicAlarmMath.AlarmSourceKind.PLAYLIST, null, playlist, "晨间",
            listOf(song("a")), 0,
        )
        assertEquals(playlist, ok.queue)
        assertNull(ok.fallbackNote)

        val gone = MusicAlarmMath.resolveAlarmQueue(
            MusicAlarmMath.AlarmSourceKind.PLAYLIST, null, emptyList(), "晨间",
            listOf(song("a")), 0,
        )
        assertEquals(listOf("a"), gone.queue.map { it.id })
        assertTrue(gone.fallbackNote!!.contains("晨间"))

        val nothing = MusicAlarmMath.resolveAlarmQueue(
            MusicAlarmMath.AlarmSourceKind.PLAYLIST, null, emptyList(), null,
            emptyList(), 0,
        )
        assertTrue(nothing.queue.isEmpty())
        assertTrue(nothing.fallbackNote!!.contains("没有可播放"))
    }

    @Test
    fun snoozePlan_limitsAndTrigger() {
        val now = 1_000_000L
        val plan = MusicAlarmMath.snoozePlan(now, snoozeCount = 0, 3, 5)
        assertTrue(plan.allowed)
        assertEquals(now + 5 * 60_000L, plan.triggerAtMs)
        assertEquals(1, plan.nextCount)

        // 10 分钟档；非法档位回退默认 5 分钟，不编造时长
        assertEquals(
            now + 10 * 60_000L,
            MusicAlarmMath.snoozePlan(now, 0, 3, 10).triggerAtMs,
        )
        assertEquals(
            now + MusicAlarmMath.DEFAULT_SNOOZE_MINUTES * 60_000L,
            MusicAlarmMath.snoozePlan(now, 0, 3, 7).triggerAtMs,
        )

        // 达到上限 / 上限为 0 都不许贪睡，并给人话原因
        val capped = MusicAlarmMath.snoozePlan(now, snoozeCount = 3, 3, 5)
        assertEquals(false, capped.allowed)
        assertTrue(capped.reason!!.contains("上限"))
        assertEquals(false, MusicAlarmMath.snoozePlan(now, 0, 0, 5).allowed)
        assertEquals(2, MusicAlarmMath.snoozeRemaining(1, 3))
        assertEquals(0, MusicAlarmMath.snoozeRemaining(9, 3))
    }
}
