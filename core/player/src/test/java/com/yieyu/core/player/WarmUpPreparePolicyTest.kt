package com.yieyu.core.player

import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmUpPreparePolicyTest {

    @Test
    fun warmUpSuccess_prepareInEveryStateExceptEnded() {
        // IDLE：常规 prepare
        assertTrue(WarmUpPreparePolicy.shouldPrepare(Player.STATE_IDLE))
        // BUFFERING：此前只认 IDLE 会卡缓冲等看门狗，必须也 prepare
        assertTrue(WarmUpPreparePolicy.shouldPrepare(Player.STATE_BUFFERING))
        // READY：已 prepared 时 Media3 无操作，不打断正在播的流
        assertTrue(WarmUpPreparePolicy.shouldPrepare(Player.STATE_READY))
        // ENDED：已播完，不搅乱结束态
        assertFalse(WarmUpPreparePolicy.shouldPrepare(Player.STATE_ENDED))
    }
}
