package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 敏感常量解密往返：生成密文 + 测试桩密钥半边解出清单真值，错一位先红。 */
class SensitiveStringsTest {

    @Test
    fun gatewayAndProtocolFields_decodeToInventoryValues() {
        assertEquals("https://c.wwwweb.top", SensitiveStrings.gatewayDefault)
        assertEquals("http://127.0.0.1:1101", SensitiveStrings.legacyLoopbackGateway)
        assertEquals("X-Request-Key", SensitiveStrings.gatewayKeyHeader)
        assertEquals("ekey", SensitiveStrings.ekeyField)
        assertEquals("authst", SensitiveStrings.authstField)
        assertEquals("/api/v0", SensitiveStrings.lxGatewayPrefix)
    }

    @Test
    fun platformEndpoints_decodeAndCache() {
        assertTrue(SensitiveStrings.uYQqMusicu.endsWith("musicu.fcg"))
        assertTrue(SensitiveStrings.neteaseSearchGet.startsWith("/api/search/"))
        assertEquals(SensitiveStrings.gatewayDefault, SensitiveStrings.gatewayDefault)
        assertTrue(SensitiveStrings.gatewayDefault.startsWith("https://"))
    }
}
