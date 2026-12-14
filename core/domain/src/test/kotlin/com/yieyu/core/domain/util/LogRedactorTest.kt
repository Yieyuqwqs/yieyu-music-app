package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactorTest {

    @Test
    fun cookieLine_fullyMasked_stackKept() {
        val out = LogRedactor.redact(
            "Cookie: MUSIC_U=abc123; __csrf=xyz789\n" +
                "\tat com.yieyu.music.Foo.bar(Foo.kt:42)",
        )
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("xyz789"))
        assertTrue(out.contains("Cookie: ${LogRedactor.MASK}"))
        assertTrue(out.contains("Foo.kt:42"))
    }

    @Test
    fun keyValues_maskedKeysKept() {
        val out = LogRedactor.redact(
            """{"token":"sekret","apiKey": "k-123", "password":"hunter2"}""",
        )
        assertFalse(out.contains("sekret"))
        assertFalse(out.contains("k-123"))
        assertFalse(out.contains("hunter2"))
        assertTrue(out.contains("\"token\":\"${LogRedactor.MASK}\""))
    }

    @Test
    fun gatewayCardKey_allKeyNamesMasked() {
        // 网关卡密的各种键名形态：请求体 authst / 设置项 / 中文键名 / URL 参数
        val out = LogRedactor.redact(
            """{"platform":"qq","authst":"test-card-123"}""" + "\n" +
                "gatewayCardKey=test-card-456 cardKey: test-card-789\n" +
                "卡密：test-card-000 卡密=test-card-111\n" +
                "GET https://gateway.example.com/app/getUrl?authst=test-card-222&quality=flac",
        )
        for (leaked in listOf(
            "test-card-123", "test-card-456", "test-card-789",
            "test-card-000", "test-card-111", "test-card-222",
        )) {
            assertFalse("卡密不应出现在日志里: $leaked", out.contains(leaked))
        }
        // 键名与非敏感参数保留，排查时看得出带了卡密、请求的什么档位
        assertTrue(out.contains("\"authst\":\"${LogRedactor.MASK}\""))
        assertTrue(out.contains("quality=flac"))
        assertTrue(out.contains("\"platform\":\"qq\""))
    }

    @Test
    fun bearerAndRequestKey_masked() {
        val out = LogRedactor.redact(
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig\n" +
                "X-Request-Key: abcdef123456",
        )
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(out.contains("abcdef123456"))
    }

    @Test
    fun signedUrlParams_maskedOthersKept() {
        val out = LogRedactor.redact(
            "GET https://cdn.example.com/song.mp3?sign=deadbeef&quality=flac",
        )
        assertFalse(out.contains("deadbeef"))
        assertTrue(out.contains("quality=flac"))
        assertTrue(out.contains("cdn.example.com/song.mp3"))
    }

    @Test
    fun emailAndPhone_masked() {
        val out = LogRedactor.redact("user someone@example.com 13812345678 failed")
        assertFalse(out.contains("someone@example.com"))
        assertFalse(out.contains("13812345678"))
    }

    @Test
    fun urlUserinfoAndLoginParams_masked() {
        val out = LogRedactor.redact(
            "GET https://alice:hunter2@gateway.example.com/play?dfid=DEV123&qrsig=QR456&quality=flac",
        )
        assertFalse(out.contains("alice"))
        assertFalse(out.contains("hunter2"))
        assertFalse(out.contains("DEV123"))
        assertFalse(out.contains("QR456"))
        assertTrue(out.contains("gateway.example.com/play"))
        assertTrue(out.contains("quality=flac"))
    }

    @Test
    fun plainStack_untouched() {
        val stack = "java.lang.IllegalStateException: tokenizer=fast mode=on\n" +
            "\tat com.yieyu.music.MainActivity.onCreate(MainActivity.kt:100)"
        assertEquals(stack, LogRedactor.redact(stack))
        assertEquals("", LogRedactor.redact(""))
    }

    @Test
    fun ekeyValues_masked() {
        val out = LogRedactor.redact(
            "{\"ekey\":\"aGVsbG8rd29ybGQ=\",\"qmc2_ekey\":\"c2VjcmV0a2V5\"} " +
                "GET https://cdn.example.com/a.mflac?ekey=URLKEY123&quality=flac",
        )
        assertFalse(out.contains("aGVsbG8rd29ybGQ="))
        assertFalse(out.contains("c2VjcmV0a2V5"))
        assertFalse(out.contains("URLKEY123"))
        assertTrue(out.contains("quality=flac"))
    }
}
