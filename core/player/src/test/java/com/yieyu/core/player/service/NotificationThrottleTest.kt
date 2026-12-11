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
        favorite: Boolean = false,
        hasPrev: Boolean = true,
        hasNext: Boolean = true,
    ) = NotificationThrottle.Key(song, playing, favorite, hasPrev, hasNext)

    @Test
    fun sameKey_neverRerenders() {
        val throttle = NotificationThrottle()
        assertTrue(throttle.shouldRender(key()))
        repeat(99) { assertFalse(throttle.shouldRender(key())) }
        assertEquals("相同语义只该渲染一次", 1, throttle.rendered)
    }

    @Test
    fun progressOrBufferChanges_doNotTrigger() {
        val throttle = NotificationThrottle()
        throttle.shouldRender(key())
        repeat(50) { assertFalse(throttle.shouldRender(key())) }
        assertEquals(1, throttle.rendered)
    }

    @Test
    fun eachSemanticChange_rendersOnce() {
        val throttle = NotificationThrottle()
        assertTrue(throttle.shouldRender(key(song = "a")))
        assertTrue(throttle.shouldRender(key(song = "b")))
        assertTrue(throttle.shouldRender(key(song = "b", playing = false)))
        assertTrue(throttle.shouldRender(key(song = "b", playing = false, favorite = true)))
        assertEquals(4, throttle.rendered)
    }

    @Test
    fun switchingBack_rerenders() {
        val throttle = NotificationThrottle()
        assertTrue(throttle.shouldRender(key(song = "a")))
        assertTrue(throttle.shouldRender(key(song = "b")))
        assertTrue(throttle.shouldRender(key(song = "a")))
        assertEquals(3, throttle.rendered)
    }

    @Test
    fun metadataChange_rerenders() {
        val throttle = NotificationThrottle()
        assertTrue(throttle.shouldRender(key()))
        assertTrue(
            throttle.shouldRender(
                NotificationThrottle.Key(
                    songId = "a",
                    isPlaying = true,
                    isFavorite = false,
                    hasPrevious = true,
                    hasNext = true,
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
    fun reset_clearsState() {
        val throttle = NotificationThrottle()
        throttle.shouldRender(key())
        throttle.reset()
        assertEquals(0, throttle.rendered)
        assertTrue(throttle.shouldRender(key()))
    }
}
