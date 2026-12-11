package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 收听统计状态机：有效播放门槛、检查点、切歌/暂停/播完结算、重播重新计数、
 * 倍速折算与冻结封顶。这里错了不崩溃，只是榜单悄悄算错，所以逐条钉住。
 */
class StatsSessionTrackerTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = "歌$id", artist = "歌手", source = source)

    private fun StatsSessionTracker.sample(
        nowMs: Long,
        current: Song?,
        playing: Boolean = true,
        completed: Boolean = false,
        positionMs: Long = 0L,
        durationMs: Long = 240_000L,
        speed: Float = 1f,
    ) = onSample(nowMs, current, playing, completed, positionMs, durationMs, speed)

    /** 从 [fromMs] 起每秒喂一个播放采样，位置随墙钟走；返回全部结算 */
    private fun StatsSessionTracker.playSeconds(
        current: Song,
        fromMs: Long,
        seconds: Int,
        startPositionMs: Long = 0L,
        durationMs: Long = 240_000L,
        speed: Float = 1f,
    ): List<StatsSessionTracker.Flush> {
        val flushes = mutableListOf<StatsSessionTracker.Flush>()
        for (i in 1..seconds) {
            flushes += sample(
                nowMs = fromMs + i * 1_000L,
                current = current,
                positionMs = startPositionMs + (i * 1_000L * speed).toLong(),
                durationMs = durationMs,
                speed = speed,
            )
        }
        return flushes
    }

    @Test
    fun effectivePlay_crossesAtThirtySecondsExactlyOnce() {
        val tracker = StatsSessionTracker()
        val s = song("1")
        assertTrue(tracker.sample(0L, s).isEmpty())
        // 29 秒还不算，门槛在第 30 秒跨过且立刻结算（进程被杀也不丢计数）
        assertTrue(tracker.playSeconds(s, 0L, 29).isEmpty())
        val crossed = tracker.playSeconds(s, 29_000L, 1, startPositionMs = 29_000L)
        assertEquals(1, crossed.size)
        assertEquals(30_000L, crossed[0].listenedDeltaMs)
        assertTrue(crossed[0].effectivePlay)
        // 继续听不再重复计数，攒够检查点只结算时长
        val later = tracker.playSeconds(s, 30_000L, 30, startPositionMs = 30_000L)
        assertEquals(1, later.size)
        assertEquals(30_000L, later[0].listenedDeltaMs)
        assertEquals(false, later[0].effectivePlay)
    }

    @Test
    fun effectivePlay_shortSongUsesRatioWithFloor() {
        val tracker = StatsSessionTracker()
        val s = song("short")
        tracker.sample(0L, s, durationMs = 20_000L)
        // 20 秒的歌听满一半（10 秒，恰达下限）即算一次
        val flushes = tracker.playSeconds(s, 0L, 10, durationMs = 20_000L)
        assertEquals(1, flushes.size)
        assertTrue(flushes[0].effectivePlay)
        assertEquals(10_000L, flushes[0].listenedDeltaMs)
    }

    @Test
    fun pause_flushesTailAndPausedTimeNotCounted() {
        val tracker = StatsSessionTracker()
        val s = song("1")
        tracker.sample(0L, s)
        tracker.playSeconds(s, 0L, 5)
        val paused = tracker.sample(6_000L, s, playing = false, positionMs = 5_000L)
        assertEquals(listOf(5_000L), paused.map { it.listenedDeltaMs })
        // 暂停期间的采样不累计，恢复后只算真正出声的 1 秒
        assertTrue(tracker.sample(16_000L, s, playing = false, positionMs = 5_000L).isEmpty())
        tracker.sample(17_000L, s, positionMs = 6_000L)
        val tail = tracker.sample(18_000L, s, playing = false, positionMs = 6_000L)
        assertEquals(listOf(1_000L), tail.map { it.listenedDeltaMs })
    }

    @Test
    fun switchSong_flushesPreviousAndStartsFresh() {
        val tracker = StatsSessionTracker()
        val a = song("a")
        val b = song("b")
        tracker.sample(0L, a)
        tracker.playSeconds(a, 0L, 8)
        val flushed = tracker.sample(9_000L, b)
        assertEquals(1, flushed.size)
        assertEquals("a", flushed[0].song.id)
        assertEquals(8_000L, flushed[0].listenedDeltaMs)
        // 同 id 不同平台是两首歌，同样结算上一段
        tracker.playSeconds(b, 9_000L, 3)
        val crossPlatform = tracker.sample(13_000L, song("b", MusicPlatform.QQ))
        assertEquals(listOf(3_000L), crossPlatform.map { it.listenedDeltaMs })
        assertEquals(MusicPlatform.NETEASE, crossPlatform[0].song.source)
    }

    @Test
    fun completedAndStop_flushAndReset() {
        val tracker = StatsSessionTracker()
        val s = song("1")
        tracker.sample(0L, s)
        tracker.playSeconds(s, 0L, 4)
        val done = tracker.sample(5_000L, s, completed = true, positionMs = 240_000L)
        assertEquals(listOf(4_000L), done.map { it.listenedDeltaMs })
        // 播完后同一首再采样是新的一次收听，不接着旧账算
        tracker.sample(6_000L, s)
        tracker.playSeconds(s, 6_000L, 2)
        val stopped = tracker.sample(9_000L, null)
        assertEquals(listOf(2_000L), stopped.map { it.listenedDeltaMs })
        assertTrue(tracker.finish().isEmpty())
    }

    @Test
    fun speed_scalesListenedAndClamps() {
        val tracker = StatsSessionTracker()
        val s = song("1")
        tracker.sample(0L, s, speed = 2f)
        // 2 倍速听 15 秒墙钟 = 30 秒内容，跨过有效门槛
        val flushes = tracker.playSeconds(s, 0L, 15, speed = 2f)
        assertEquals(1, flushes.size)
        assertEquals(30_000L, flushes[0].listenedDeltaMs)
        assertTrue(flushes[0].effectivePlay)

        val clamped = StatsSessionTracker()
        clamped.sample(0L, s, speed = 100f)
        clamped.sample(1_000L, s, positionMs = 4_000L, speed = 100f)
        // 倍速钳到 4：1 秒墙钟最多算 4 秒内容
        assertEquals(listOf(4_000L), clamped.finish().map { it.listenedDeltaMs })
    }

    @Test
    fun frozenProcess_tickDeltaCapped() {
        val tracker = StatsSessionTracker()
        val s = song("1")
        tracker.sample(0L, s)
        // 进程被冻结一小时后回来：这一 tick 最多算 5 秒，不把一夜算成听歌
        tracker.sample(3_600_000L, s, positionMs = 5_000L)
        assertEquals(
            listOf(StatsSessionTracker.MAX_TICK_WALL_MS),
            tracker.finish().map { it.listenedDeltaMs },
        )
    }

    @Test
    fun replayJump_settlesAndRecountsEffectivePlay() {
        val tracker = StatsSessionTracker()
        val s = song("1")
        tracker.sample(0L, s)
        tracker.playSeconds(s, 0L, 30)
        tracker.playSeconds(s, 30_000L, 5, startPositionMs = 30_000L)
        // 单曲循环：进度从 35 秒跳回开头，先结算尾巴再开新的一次
        val replay = tracker.sample(36_000L, s, positionMs = 0L)
        assertEquals(listOf(6_000L), replay.map { it.listenedDeltaMs })
        assertEquals(false, replay[0].effectivePlay)
        val second = tracker.playSeconds(s, 36_000L, 30, startPositionMs = 0L)
        assertEquals(1, second.count { it.effectivePlay })
    }

    @Test
    fun smallSeekBack_doesNotRecount() {
        val tracker = StatsSessionTracker()
        val s = song("1")
        tracker.sample(0L, s)
        tracker.playSeconds(s, 0L, 30)
        // 只往回拖 4 秒（未过重播门槛）：同一次收听，不重复计数
        tracker.sample(31_000L, s, positionMs = 26_000L)
        val rest = tracker.playSeconds(s, 31_000L, 29, startPositionMs = 26_000L)
        assertTrue(rest.none { it.effectivePlay })
    }

    @Test
    fun clockBackwards_noNegativeAccumulation() {
        val tracker = StatsSessionTracker()
        val s = song("1")
        tracker.sample(10_000L, s)
        tracker.sample(5_000L, s, positionMs = 1_000L)
        tracker.sample(6_000L, s, positionMs = 2_000L)
        assertEquals(listOf(1_000L), tracker.finish().map { it.listenedDeltaMs })
    }

    @Test
    fun finish_flushesTailOnce() {
        val tracker = StatsSessionTracker()
        val s = song("1")
        assertTrue(tracker.finish().isEmpty())
        tracker.sample(0L, s)
        tracker.playSeconds(s, 0L, 3)
        assertEquals(listOf(3_000L), tracker.finish().map { it.listenedDeltaMs })
        assertTrue(tracker.finish().isEmpty())
    }
}
