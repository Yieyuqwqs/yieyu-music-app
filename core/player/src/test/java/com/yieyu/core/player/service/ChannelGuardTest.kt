package com.yieyu.core.player.service

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渠道自愈的决策（纯函数，不碰 Android）。
 *
 * 这几条错了，真机上就是"代码全对、通知永远不显示"：
 * 1. 渠道被关成 NONE → 必须重建
 * 2. 渠道只是 low/min/def/hi → 不许动（尊重用户的静音选择）
 * 3. 渠道不存在（null）→ 交给正常的创建流程，不算自愈
 * 4. 缩写能让人一眼分辨 none / off 是"通知被关"，miss 是"还没建"
 */
class ChannelGuardTest {

    @Test
    fun noneImportance_needsReset() {
        assertTrue(
            "渠道被关成 NONE 时必须重建，否则永远不显示",
            ChannelGuard.shouldReset(NotificationManager.IMPORTANCE_NONE),
        )
    }

    @Test
    fun normalImportance_neverTouched() {
        listOf(
            NotificationManager.IMPORTANCE_MIN,
            NotificationManager.IMPORTANCE_LOW,
            NotificationManager.IMPORTANCE_DEFAULT,
            NotificationManager.IMPORTANCE_HIGH,
        ).forEach { importance ->
            assertFalse(
                "importance=$importance 是用户的选择，不许程序改",
                ChannelGuard.shouldReset(importance),
            )
        }
    }

    @Test
    fun missingChannel_isNotSelfHeal() {
        assertFalse("渠道不存在走正常创建，不算自愈", ChannelGuard.shouldReset(null))
    }

    @Test
    fun labels_areReadable() {
        assertEquals("none", ChannelGuard.label(NotificationManager.IMPORTANCE_NONE))
        assertEquals("min", ChannelGuard.label(NotificationManager.IMPORTANCE_MIN))
        assertEquals("low", ChannelGuard.label(NotificationManager.IMPORTANCE_LOW))
        assertEquals("def", ChannelGuard.label(NotificationManager.IMPORTANCE_DEFAULT))
        assertEquals("hi", ChannelGuard.label(NotificationManager.IMPORTANCE_HIGH))
        assertEquals("miss", ChannelGuard.label(null))
    }

    @Test
    fun unknownImportance_keepsNumber() {
        assertEquals("imp7", ChannelGuard.label(7))
    }
}
