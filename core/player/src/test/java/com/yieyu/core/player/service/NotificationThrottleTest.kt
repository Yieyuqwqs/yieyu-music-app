package com.yieyu.core.player.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 节流器单测：这条规则决定"通知重建次数"。
 * 写错就会变成"每秒重建一次"（卡顿 + 耗电）或"永远不更新"（显示错乱）。
 */
class NotificationThrottleTest {

    private fun key(
        song: String? = "a",
        playing: Boolean = true,
        artist: String? = "歌手",
    ) = NotificationThrottle.Key(songId = song, isPlaying = playing, artist = artist)

    /**
     * 模拟生产调用方（YieyuMediaNotificationProvider）的两阶段用法：
     * 先 needsRender 判断、构建成功后 commit。节流器刻意不提供合一的
     * shouldRender——构建失败时指纹不能被提前记下（见 needsRender 单测）。
     */
    private fun NotificationThrottle.render(key: NotificationThrottle.Key): Boolean =
        needsRender(key).also { needed -> if (needed) commit(key) }

    @Test
    fun sameKey_neverRerenders() {
        val throttle = NotificationThrottle()
        assertTrue(throttle.render(key()))
        repeat(99) { assertFalse(throttle.render(key())) }
        assertEquals("相同语义只该渲染一次", 1, throttle.rendered)
    }

    @Test
    fun progressOrBufferChanges_doNotTrigger() {
        val throttle = NotificationThrottle()
        throttle.render(key())
        repeat(50) { assertFalse(throttle.render(key())) }
        assertEquals(1, throttle.rendered)
    }

    @Test
    fun eachSemanticChange_rendersOnce() {
        val throttle = NotificationThrottle()
        assertTrue(throttle.render(key(song = "a")))
        assertTrue(throttle.render(key(song = "b")))
        assertTrue(throttle.render(key(song = "b", playing = false)))
        assertTrue(throttle.render(key(song = "b", playing = false, artist = "另一位歌手")))
        assertEquals(4, throttle.rendered)
    }

    @Test
    fun switchingBack_rerenders() {
        val throttle = NotificationThrottle()
        assertTrue(throttle.render(key(song = "a")))
        assertTrue(throttle.render(key(song = "b")))
        assertTrue(throttle.render(key(song = "a")))
        assertEquals(3, throttle.rendered)
    }

    @Test
    fun metadataChange_rerenders() {
        val throttle = NotificationThrottle()
        assertTrue(throttle.render(key()))
        assertTrue(
            throttle.render(
                NotificationThrottle.Key(
                    songId = "a",
                    isPlaying = true,
                    artist = "歌手",
                    title = "新标题",
                ),
            ),
        )
    }

    @Test
    fun needsRender_doesNotCommitUntilSuccess() {
        val throttle = NotificationThrottle()
        assertTrue(throttle.needsRender(key()))
        // 构建失败不 commit：下次同 key 仍需要渲染
        assertTrue(throttle.needsRender(key()))
        throttle.commit(key())
        assertFalse(throttle.needsRender(key()))
        assertEquals(1, throttle.rendered)
    }

    @Test
    fun invalidate_forcesOneRerender() {
        // 异步封面到达走这条：指纹没变也要重建一次，之后恢复节流
        val throttle = NotificationThrottle()
        throttle.render(key())
        throttle.invalidate()
        assertTrue(throttle.render(key()))
        assertFalse(throttle.render(key()))
    }

    @Test
    fun reset_clearsState() {
        val throttle = NotificationThrottle()
        throttle.render(key())
        throttle.reset()
        assertEquals(0, throttle.rendered)
        assertTrue(throttle.render(key()))
    }
}
