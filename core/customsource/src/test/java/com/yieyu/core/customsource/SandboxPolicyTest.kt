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
            allowPrivateNetwork = true,
        )
    }

    @Test
    fun validate_localHttpAllowedWithoutCleartextSwitch() {
        // 本机/局域网自建网关（如 127.0.0.1:1101）：用户开了脚本局域网开关后
        // http 自动放行，不要求再开 ALLOW_HTTP；异形写法还原后同样认
        val local = listOf(
            "http://127.0.0.1:1101/api?id=1",
            "http://localhost:1101/api",
            "http://sub.localhost:1101/api",
            "http://192.168.1.10:1101/api",
            "http://10.0.0.5:1101/api",
            "http://172.16.0.9:1101/api",
            "http://172.31.255.1/api",
            "http://[::1]:1101/api",
            "http://[fd00::1]:1101/api",
            "http://mygateway.local:1101/api",
            "http://0x7f000001:1101/api",
            "http://2130706433:1101/api",
            "http://[::ffff:127.0.0.1]:1101/api",
        )
        for (url in local) {
            SandboxHttpPolicy.validate(
                SandboxRequest(url = url),
                allowCleartext = false,
                allowPrivateNetwork = true,
            )
            // 默认（开关关）私网一律拦截，脚本不许探测内网
            try {
                SandboxHttpPolicy.validate(
                    SandboxRequest(url = url), allowCleartext = true,
                )
                fail("私网默认应拒绝：$url")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
        // 公网 http 仍须 ALLOW_HTTP；172.32 已出私网段、公网域名
        // 即使长得像内网名也不放行
        for (url in listOf(
            "http://api.example.com/",
            "http://172.32.0.1/api",
            "http://8.8.8.8/api",
            "http://localhost.example.com/api",
        )) {
            try {
                SandboxHttpPolicy.validate(
                    SandboxRequest(url = url), allowCleartext = false,
                )
                fail("公网明文应拒绝：$url")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
        // 元数据封禁优先于本地放行：链路本地段里的元数据端点照拦
        for (url in listOf(
            "http://169.254.169.254/latest/meta-data/",
            "http://100.100.100.200/latest/meta-data/",
            "http://metadata.google.internal/computeMetadata/v1/",
        )) {
            try {
                SandboxHttpPolicy.validate(
                    SandboxRequest(url = url), allowCleartext = false,
                )
                fail("元数据端点应拒绝：$url")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
    }

    @Test
    fun validate_clampsTimeout() {
        val checked = SandboxHttpPolicy.validate(
            SandboxRequest(url = "https://api.example.com/", timeoutMs = 999_999L),
            allowCleartext = false,
        )
        assertEquals(SandboxLimits.MAX_REQUEST_TIMEOUT_MS, checked.timeoutMs)
        // 下限同样钳：0/负超时不能变成无限等
        val low = SandboxHttpPolicy.validate(
            SandboxRequest(url = "https://api.example.com/", timeoutMs = 0L),
            allowCleartext = false,
        )
        assertEquals(1_000L, low.timeoutMs)
    }

    @Test
    fun validate_blockedMetadataHostCannotBeDisguised() {
        // 尾随点 / 大小写 / inet_aton 异形 IP 都会被 HTTP 栈规范化成被封地址
        val disguised = listOf(
            "https://metadata.google.internal./computeMetadata/v1/",
            "https://METADATA.GOOGLE.INTERNAL/computeMetadata/v1/",
            "https://169.254.169.254./latest/meta-data/",
            "https://0xA9FEA9FE/latest/meta-data/",
            "https://169.254.43518/latest/meta-data/",
            // 八进制 / 单整数 / IPv4 映射 IPv6 / IMDS IPv6 同样要还原后比对
            "https://0251.0376.0251.0376/latest/meta-data/",
            "https://2852039166/latest/meta-data/",
            "https://[::ffff:169.254.169.254]/latest/meta-data/",
            "https://[::ffff:a9fe:a9fe]/latest/meta-data/",
            "https://[fd00:ec2::254]/latest/meta-data/",
        )
        for (url in disguised) {
            try {
                SandboxHttpPolicy.validate(SandboxRequest(url = url), allowCleartext = false)
                fail("应拒绝伪装的元数据地址：$url")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
    }

    @Test
    fun validate_methodBlankDefaultsAndUnknownRejected() {
        val checked = SandboxHttpPolicy.validate(
            SandboxRequest(url = "https://api.example.com/", method = "  "),
            allowCleartext = false,
        )
        assertEquals("GET", checked.method)
        for (method in listOf("CONNECT", "OPTIONS", "TRACE", "FOO")) {
            try {
                SandboxHttpPolicy.validate(
                    SandboxRequest(url = "https://api.example.com/", method = method),
                    allowCleartext = false,
                )
                fail("应拒绝方法 $method")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
    }

    @Test
    fun validate_bodySizeLimitCountsUtf8Bytes() {
        val atLimit = "a".repeat(SandboxLimits.MAX_REQUEST_BODY_BYTES)
        SandboxHttpPolicy.validate(
            SandboxRequest(url = "https://api.example.com/", method = "POST", body = atLimit),
            allowCleartext = false,
        )
        try {
            SandboxHttpPolicy.validate(
                SandboxRequest(
                    url = "https://api.example.com/",
                    method = "POST",
                    body = atLimit + "a",
                ),
                allowCleartext = false,
            )
            fail("超限请求体应拒绝")
        } catch (e: CustomSourceException) {
            // 预期
        }
        // 多字节字符按 UTF-8 字节数算，不是字符数
        val multibyte = "歌".repeat(SandboxLimits.MAX_REQUEST_BODY_BYTES / 3 + 1)
        try {
            SandboxHttpPolicy.validate(
                SandboxRequest(url = "https://api.example.com/", method = "POST", body = multibyte),
                allowCleartext = false,
            )
            fail("多字节请求体按字节超限应拒绝")
        } catch (e: CustomSourceException) {
            // 预期
        }
    }

    @Test
    fun validate_headersTrimmedForbiddenStrippedCaseInsensitive() {
        val checked = SandboxHttpPolicy.validate(
            SandboxRequest(
                url = "https://api.example.com/",
                headers = mapOf(
                    " Host " to "evil.example.com",
                    "CONTENT-LENGTH" to "999",
                    "Proxy-Authorization" to "Basic x",
                    // 脚本自带 accept-encoding 会关掉 OkHttp 透明解压，
                    // 压缩字节回给脚本等于每条回退线都失败：宿主剥掉
                    "Accept-Encoding" to "gzip, deflate, br",
                    " X-Ok " to "1",
                    "" to "blank-name",
                ),
            ),
            allowCleartext = false,
        )
        assertEquals(mapOf("X-Ok" to "1"), checked.headers)
    }

    @Test
    fun validate_malformedUrlsRejected() {
        for (url in listOf("", "not a url", "https:///path-only", "//api.example.com/x")) {
            try {
                SandboxHttpPolicy.validate(SandboxRequest(url = url), allowCleartext = false)
                fail("应拒绝不合法地址：'$url'")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
        // 局域网自建网关是正经用法：用户开脚本局域网开关后放行
        SandboxHttpPolicy.validate(
            SandboxRequest(url = "http://10.0.0.5:1101/api"),
            allowCleartext = true,
            allowPrivateNetwork = true,
        )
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
