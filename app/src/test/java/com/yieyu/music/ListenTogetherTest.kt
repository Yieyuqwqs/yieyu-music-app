package com.yieyu.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenTogetherTest {
    @Test fun progressFollowsServerClock() {
        assertEquals(65000L, ListenSync.positionAt(60000L, true, 100000L, 104000L, 1000L))
        assertEquals(60000L, ListenSync.positionAt(60000L, false, 100000L, 104000L, 1000L))
    }

    @Test fun seekOnlyBeyondThreshold() {
        assertTrue(ListenSync.shouldSeek(10000L, 12000L))
        assertFalse(ListenSync.shouldSeek(10000L, 11000L))
    }

    @Test fun listenBaseUsesSiblingPort() {
        assertEquals("http://host:18081", ListenSync.baseUrl("http://host:8080"))
        assertEquals("http://host:18081", ListenSync.baseUrl("http://host:18083"))
        assertEquals(
            "http://47.93.170.110:18081",
            ListenSync.baseUrl(
                com.yieyu.core.domain.util.SensitiveStrings.publicGatewayBase,
            ),
        )
    }
}
