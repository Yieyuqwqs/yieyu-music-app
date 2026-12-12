package com.yieyu.core.player.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 通知封面位图封顶：2000x2000 原图此前整张进通知 parcel
 * （15.6MB），最长边必须压到 1024；小图不放大不降质。
 */
class NotificationArtworkSizeTest {

    @Test
    fun capsLongestSideAt1024() {
        assertEquals(1024 to 1024, NotificationArtworkSize.target(2000, 2000, 1024))
        assertEquals(1024 to 512, NotificationArtworkSize.target(4000, 2000, 1024))
        assertEquals(512 to 1024, NotificationArtworkSize.target(1000, 2000, 1024))
    }

    @Test
    fun smallArtworkUntouched() {
        assertEquals(1024 to 1024, NotificationArtworkSize.target(1024, 1024, 1024))
        assertEquals(600 to 600, NotificationArtworkSize.target(600, 600, 1024))
        assertEquals(0 to 0, NotificationArtworkSize.target(0, 0, 1024))
    }
}
