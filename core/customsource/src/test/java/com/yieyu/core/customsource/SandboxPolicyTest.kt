package com.yieyu.core.customsource

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SandboxHttpPolicyTest {

    @Test
    fun validate_allowsHttpsAndStripsForbiddenHeaders() {
        val checked = SandboxHttpPolicy.validate(
            SandboxRequest(
                url = "https://api.example.com/url?id=1",
                method = "post",
                headers = mapOf("Host" to "evil.example.com", "X-Test" to "1"),
                body = "{}",
            ),
            allowCleartext = false,
        )
        assertEquals("POST", checked.method)
        assertEquals(mapOf("X-Test" to "1"), checked.headers)
    }

    @Test
    fun validate_rejectsDangerousRequests() {
        val cases = listOf(
            SandboxRequest(url = "file:///etc/passwd"),
            SandboxRequest(url = "javascript:alert(1)"),
            SandboxRequest(url = "https://user:pass@api.example.com/"),
            SandboxRequest(url = "https://169.254.169.254/latest/meta-data/"),
            SandboxRequest(url = "https://api.example.com/", method = "TRACE"),
            SandboxRequest(url = "http://api.example.com/"), // 明文未放行
        )
        for (request in cases) {
            try {
                SandboxHttpPolicy.validate(request, allowCleartext = false)
                fail("应拒绝：${request.url} ${request.method}")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
        // 用户显式放行明文后 http 可用（自建网关场景）
        SandboxHttpPolicy.validate(
            SandboxRequest(url = "http://192.168.1.10:1101/api"),
            allowCleartext = true,
        )
    }

    @Test
    fun validate_clampsTimeout() {
        val checked = SandboxHttpPolicy.validate(
            SandboxRequest(url = "https://api.example.com/", timeoutMs = 999_999L),
            allowCleartext = false,
        )
        assertEquals(SandboxLimits.MAX_REQUEST_TIMEOUT_MS, checked.timeoutMs)
    }
}

class HostCryptoTest {

    @Test
    fun md5_knownVector() {
        // RFC 1321 测试向量
        assertEquals("900150983cd24fb0d6963f7d28e17f72", HostCrypto.md5("abc"))
    }

    @Test
    fun aesCbc_roundTripViaCipherDecrypt() {
        val key = "0123456789abcdef".toByteArray()
        val iv = "abcdef0123456789".toByteArray()
        val data = "hello custom source".toByteArray()
        val encrypted = HostCrypto.aesEncrypt(data, "aes-128-cbc", key, iv)
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.IvParameterSpec(iv),
        )
        assertEquals(String(data), String(cipher.doFinal(encrypted)))
    }

    @Test
    fun zlib_roundTrip() {
        val data = "落雪自定义源 zlib 测试".repeat(20).toByteArray()
        val restored = HostCrypto.inflate(HostCrypto.deflate(data))
        assertEquals(String(data), String(restored))
    }

    @Test
    fun buffer_encodings() {
        assertEquals("aGVsbG8=", HostCrypto.bufferToString("hello".toByteArray(), "base64"))
        assertEquals("hello", String(HostCrypto.bufferFrom("aGVsbG8=", "base64")))
        assertEquals("68656c6c6f", HostCrypto.bufferToString("hello".toByteArray(), "hex"))
    }

    @Test
    fun handle_rejectsUnknownOp() {
        try {
            HostCrypto.handle("""{"op":"readFile","path":"/etc/passwd"}""")
            fail("未知工具操作应被拒绝")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("不支持"))
        }
    }
}
