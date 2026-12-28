package com.yieyu.music

import org.junit.Assert.assertEquals
import org.junit.Test
import com.yieyu.core.domain.util.DownloadQueueMessage

/** 下载入队文案收口：四页 ViewModel 共用，added=0 是去重命中，
 * 文案与收口前各页逐字一致。 */
class DownloadQueueMessageTest {

    @Test
    fun single_reportsQualityOrAlreadyQueued() {
        assertEquals("这首已经在下载队列里了", DownloadQueueMessage.single(0, "无损"))
        assertEquals("已加入下载队列（无损）", DownloadQueueMessage.single(1, "无损"))
    }

    @Test
    fun batch_reportsAddedCountOrAlreadyQueued() {
        assertEquals("这些歌已经在下载队列里了", DownloadQueueMessage.batch(0))
        assertEquals("已加入下载队列 3 首", DownloadQueueMessage.batch(3))
    }
}
