package com.yieyu.core.domain.util

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Test

class ObfuscatedStringsTest {

    /**
     * 测试向量钉住算法：Kotlin / C++(security_jni.cpp) / Gradle 编码
     * 三处实现任何一处漂移，这里或真机签名先红。
     * "yieyu" 编码为 c8a6280b44（构建期脚本同算法生成）。
     */
    @Test
    fun decode_testVector() {
        assertEquals("yieyu", ObfuscatedStrings.decode("c8a6280b44"))
        assertEquals("", ObfuscatedStrings.decode(""))
        assertEquals("", ObfuscatedStrings.decode("zz"))
        assertEquals("", ObfuscatedStrings.decode("abc"))
    }

    /**
     * 盐的明文不进源码（含测试）：只钉 SHA-256，解错一位就对不上。
     * 酷狗签名是 MD5(盐+参数+盐)，盐错了服务端直接拒——这条测试
     * 等于把「真机才发现签名全挂」提前到 CI。
     */
    @Test
    fun salts_decodeToKnownDigests() {
        assertEquals(
            "e1c210be5228d55696e1cb87d1418a03e881bcf6b4efdaaa9c73de639627ddd6",
            sha256Hex(ObfuscatedStrings.kugouAndroidSalt),
        )
        assertEquals(
            "285c2c548e20cf0b69df6f10810699896691ef28f61e3416792d5ff3a5b25f08",
            sha256Hex(ObfuscatedStrings.kugouWebSalt),
        )
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
}
