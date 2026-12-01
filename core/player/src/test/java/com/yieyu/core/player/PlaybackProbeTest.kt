package com.yieyu.core.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 黑匣子的契约测试。
 *
 * 这几条错了，导出诊断时就又回到"只能靠截图猜"：
 * 1. 最新帧必须是最新写入的（不是随便一帧）
 * 2. 超容量只留最近的，且按时间升序（导出可读）
 * 3. 重复事件去重（否则 500ms 一条把现场冲光）
 * 4. 典型故障能被判读出来（想播没播 / 列表空 / 时长未知）
 * 5. 渲染必须含六个关键字段（少一个就判不出断点）
 */
class PlaybackProbeTest {

    @Before
    fun setUp() = PlaybackProbe.reset()

    @After
    fun tearDown() = PlaybackProbe.reset()

    private fun frame(
        state: String = "READY",
        want: Boolean = true,
        playing: Boolean = true,
        items: Int = 3,
        posMs: Long = 1000L,
        durMs: Long = 200000L,
        err: String = "-",
    ) = PlaybackProbe.record(state, want, playing, items, posMs, durMs, err)

    @Test
    fun latest_isTheNewestFrame() {
        frame(state = "IDLE", playing = false)
        frame(state = "BUFFERING", playing = false)
        frame(state = "READY", playing = true)

        val snapshot = PlaybackProbe.snapshot()
        assertEquals("READY", snapshot.latest?.state)
        assertEquals(true, snapshot.latest?.playing)
        assertEquals(3, snapshot.framesSeen)
    }

    @Test
    fun ring_keepsOnlyRecentAndInOrder() {
        repeat(PlaybackProbe.CAPACITY + 6) { index -> frame(posMs = index.toLong()) }

        val snapshot = PlaybackProbe.snapshot()
        assertEquals("只保留最近 " + PlaybackProbe.CAPACITY + " 帧", PlaybackProbe.CAPACITY, snapshot.frames.size)
        assertEquals("总数要如实记下", PlaybackProbe.CAPACITY + 6, snapshot.framesSeen)
        // 写 30 帧、只留 24 帧 → 留下的是第 7~30 次写入（下标 6~29）。
        // 这个 6 用表达式写出来，不心算：本地跑不了单测，猜一个数字就要等 5 分钟 CI 才知道错。
        val total = PlaybackProbe.CAPACITY + 6
        val oldestKept = (total - PlaybackProbe.CAPACITY).toLong()
        assertEquals("最旧的帧下标", oldestKept, snapshot.frames.first().posMs)
        assertEquals("最旧的帧序号（1 起）", oldestKept + 1, snapshot.frames.first().seq.toLong())
        assertEquals("最新的帧序号", total.toLong(), snapshot.frames.last().seq.toLong())
        assertTrue("升序排列", snapshot.frames.map { it.seq } == snapshot.frames.map { it.seq }.sorted())
    }

    @Test
    fun mark_dedupesRepeatedEvents() {
        PlaybackProbe.mark("状态 -> READY")
        PlaybackProbe.mark("状态 -> READY")
        PlaybackProbe.mark("状态 -> READY")
        PlaybackProbe.mark("播放器错误 -> ERROR_CODE_IO")

        val snapshot = PlaybackProbe.snapshot()
        assertEquals("重复事件只记一条", 2, snapshot.events.size)
        assertEquals(2, snapshot.eventsSeen)
        assertEquals(listOf("状态 -> READY", "播放器错误 -> ERROR_CODE_IO"), snapshot.events)
    }

    @Test
    fun render_flagsWantWithoutPlaying() {
        frame(state = "READY", want = true, playing = false)
        val text = PlaybackProbe.render()
        assertTrue("必须判出想播却没播", text.contains("想播却没播"))
    }

    @Test
    fun render_flagsEmptyPlaylistAndUnknownDuration() {
        frame(items = 0, durMs = -1L)
        val text = PlaybackProbe.render()
        assertTrue("播放列表为空要判出来", text.contains("播放列表为空"))
        assertTrue("时长未知要判出来", text.contains("时长未知"))
    }

    @Test
    fun render_containsAllSixKeyFields() {
        frame(state = "BUFFERING", want = false, playing = false, items = 2, posMs = 500L, durMs = 9000L, err = "-")
        val text = PlaybackProbe.render()
        listOf("状态", "playWhenReady", "isPlaying", "播放列表条数", "进度", "播放器错误").forEach { key ->
            assertTrue("诊断里缺字段：$key", text.contains(key))
        }
    }

    @Test
    fun render_whenEmpty_saysSo() {
        val text = PlaybackProbe.render()
        assertTrue("没有状态时要说清楚", text.contains("还没有任何播放状态"))
    }

    @Test
    fun reset_clearsEverything() {
        frame()
        PlaybackProbe.mark("x")
        PlaybackProbe.reset()
        val snapshot = PlaybackProbe.snapshot()
        assertEquals(null, snapshot.latest)
        assertTrue(snapshot.frames.isEmpty())
        assertTrue(snapshot.events.isEmpty())
        assertEquals(0, snapshot.framesSeen)
    }
}
