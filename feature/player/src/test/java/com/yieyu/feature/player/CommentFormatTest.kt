package com.yieyu.feature.player

import org.junit.Assert.assertEquals
import org.junit.Test

class CommentFormatTest {

    private val now = 1_800_000_000_000L

    @Test
    fun relativeTime_buckets() {
        assertEquals("刚刚", formatCommentTime(now - 30_000L, now))
        assertEquals("5分钟前", formatCommentTime(now - 5 * 60_000L, now))
        assertEquals("3小时前", formatCommentTime(now - 3 * 3_600_000L, now))
        assertEquals("2天前", formatCommentTime(now - 2 * 86_400_000L, now))
        assertEquals("", formatCommentTime(0L, now))
    }

    @Test
    fun count_wanFormatting() {
        assertEquals("0", formatCount(0L))
        assertEquals("9999", formatCount(9999L))
        assertEquals("1万", formatCount(10_000L))
        assertEquals("1.2万", formatCount(12_345L))
        assertEquals("23.1万", formatCount(230_665L))
    }
}
