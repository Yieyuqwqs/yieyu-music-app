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
}
