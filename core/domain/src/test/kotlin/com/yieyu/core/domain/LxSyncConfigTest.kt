package com.yieyu.core.domain

import com.yieyu.core.domain.repository.LxSyncServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LxSyncConfigTest {

    @Test
    fun `root and user-path addresses normalise and derive endpoints`() {
        val root = LxSyncServerConfig.parse("https://sync.example.com/").getOrThrow()
        assertEquals("https://sync.example.com", root.baseUrl)
        assertEquals("https://sync.example.com/hello", root.helloUrl)
        assertEquals("https://sync.example.com/ah", root.authUrl)
        assertEquals("wss://sync.example.com", root.webSocketUrl)
        assertFalse(root.cleartextBlocked(allowCleartext = false))

        val userPath =
            LxSyncServerConfig.parse("http://192.168.1.100:9527/user1").getOrThrow()
        assertEquals("http://192.168.1.100:9527/user1/id", userPath.serverIdUrl)
        assertEquals("ws://192.168.1.100:9527/user1", userPath.webSocketUrl)
        // 局域网 http 与全 App 同一口径：自动放行
        assertFalse(userPath.cleartextBlocked(allowCleartext = false))
    }

    @Test
    fun `public cleartext is blocked unless explicitly allowed`() {
        val config = LxSyncServerConfig.parse("http://sync.example.com:9527").getOrThrow()
        assertTrue(config.cleartextBlocked(allowCleartext = false))
        assertFalse(config.cleartextBlocked(allowCleartext = true))
    }

    @Test
    fun `credentials query and reserved tails are rejected with human reasons`() {
        listOf(
            "ws://sync.example.com",
            "https://user:pass@sync.example.com",
            "https://sync.example.com/?token=1",
            "https://sync.example.com/admin",
            "https://sync.example.com/hello",
            "not a url",
            "",
        ).forEach { raw ->
            assertTrue(raw, LxSyncServerConfig.parse(raw).isFailure)
        }
    }
}
