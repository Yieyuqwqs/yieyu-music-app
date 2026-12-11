package com.yieyu.core.network.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmupPolicyTest {

    @Test
    fun `gateway host goes first then platform hosts`() {
        val hosts = WarmupPolicy.hostsToWarm(
            gatewayBaseUrl = "https://gateway.example.com:8443/api",
            platformHosts = listOf("music.163.com", "c.y.qq.com"),
        )
        assertEquals(
            listOf("gateway.example.com", "music.163.com", "c.y.qq.com"),
            hosts,
        )
    }

    @Test
    fun `cleartext gateway is not warmed`() {
        // 明文网关不预热：不为省握手把请求发到明文通道
        val hosts = WarmupPolicy.hostsToWarm(
            gatewayBaseUrl = "http://192.168.1.10:3000",
            platformHosts = listOf("music.163.com"),
        )
        assertEquals(listOf("music.163.com"), hosts)
    }

    @Test
    fun `unparseable gateway is dropped not guessed`() {
        assertEquals(
            listOf("music.163.com"),
            WarmupPolicy.hostsToWarm("not a url", listOf("music.163.com")),
        )
        assertEquals(
            listOf("music.163.com"),
            WarmupPolicy.hostsToWarm(null, listOf("music.163.com")),
        )
        assertEquals(
            listOf("music.163.com"),
            WarmupPolicy.hostsToWarm("", listOf("music.163.com")),
        )
    }

    @Test
    fun `hosts are deduped lowercased and capped`() {
        val hosts = WarmupPolicy.hostsToWarm(
            gatewayBaseUrl = "https://MUSIC.163.com/api",
            platformHosts = listOf(
                "music.163.com", "a.example.com", "b.example.com",
                "c.example.com", "d.example.com", "e.example.com",
                "f.example.com", "g.example.com",
            ),
        )
        assertEquals(WarmupPolicy.MAX_HOSTS, hosts.size)
        assertEquals("music.163.com", hosts.first())
        assertEquals(hosts.distinct(), hosts)
    }

    @Test
    fun `warmup is throttled to once per interval`() {
        assertTrue(WarmupPolicy.shouldWarm(lastWarmMs = 0L, nowMs = 1_000L))
        assertFalse(WarmupPolicy.shouldWarm(lastWarmMs = 1_000L, nowMs = 30_000L))
        assertTrue(
            WarmupPolicy.shouldWarm(
                lastWarmMs = 1_000L,
                nowMs = 1_000L + WarmupPolicy.MIN_INTERVAL_MS,
            ),
        )
    }
}
