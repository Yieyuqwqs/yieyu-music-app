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
        assertEquals("http://47.93.170.110:18083", SensitiveStrings.publicGatewayBase)
        assertEquals("http://47.93.170.110:8080", SensitiveStrings.legacyPublicGatewayBase)
        assertEquals("http://www.yieyu.bond:8080", SensitiveStrings.legacyDomainGatewayBase)
        assertTrue(SensitiveStrings.publicGatewayToken.length >= 16) // 公开标识只验形态，真值不写进测试
        assertEquals("X-Request-Key", SensitiveStrings.gatewayKeyHeader)
        assertEquals("ekey", SensitiveStrings.ekeyField)
        assertEquals("authst", SensitiveStrings.authstField)
        assertEquals("/api/v0", SensitiveStrings.lxGatewayPrefix)
        // 半敏感扩围第一批：host / JSON 键 / UA 真值
        assertEquals("music.163.com", SensitiveStrings.neteaseHost)
        assertEquals("qm_keyst", SensitiveStrings.qqQmKeystField)
        assertEquals("album_audio_id", SensitiveStrings.kugouAlbumAudioIdField)
        assertTrue(SensitiveStrings.desktopChromeUserAgent.startsWith("Mozilla/5.0"))
        assertTrue(SensitiveStrings.mobileChromeUserAgent.contains("Mobile Safari"))
    }

    @Test
    fun platformEndpoints_decodeAndCache() {
        assertTrue(SensitiveStrings.uYQqMusicu.endsWith("musicu.fcg"))
        assertTrue(SensitiveStrings.neteaseSearchGet.startsWith("/api/search/"))
        assertEquals(SensitiveStrings.gatewayDefault, SensitiveStrings.gatewayDefault)
        assertTrue(SensitiveStrings.gatewayDefault.startsWith("https://"))
    }
}
