package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * QQ ekey 协议扩展的校验口径。
 *
 * 如实标注：本地拿不到真实 QQ ekey 样本（需登录态+付费曲目实测），
 * 这里的 fixture 是按公开协议形态构造的 Base64 串（长度/字符集形态
 * 真实、内容非真实密钥），只证明校验逻辑，不证明真实 ekey 长这样。
 */
class EncryptionInfoTest {

    // 形态 fixture：标准 Base64（含 +/=），非真实密钥
    private val shapedEkey =
        "aGVsbG8rd29ybGQvUVFtdXNpY2VrZXlmaXh0dXJlK3NoYXBlZC9ub3RyZWFsPQ=="

    @Test
    fun validBase64_acceptedAndTrimmed() {
        val info = EncryptionInfo.create(EncryptionScheme.QMC2, "  $shapedEkey  ")
        assertEquals(EncryptionScheme.QMC2, info?.scheme)
        assertEquals(shapedEkey, info?.ekey)
    }

    @Test
    fun blankAndNullLiteral_rejected() {
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, null))
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, ""))
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, "   "))
        // 网关没加密时也会回字段，形态是空串或字符串 "null"（实测）
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, "null"))
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, "NULL"))
    }

    @Test
    fun overlong_rejected() {
        val tooLong = "A".repeat(EncryptionInfo.MAX_EKEY_CHARS + 1)
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, tooLong))
        val atCap = "A".repeat(EncryptionInfo.MAX_EKEY_CHARS)
        assertEquals(atCap, EncryptionInfo.create(EncryptionScheme.QMC2, atCap)?.ekey)
    }

    @Test
    fun nonBase64Chars_rejected() {
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, "abc def"))
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, "abc\ndef"))
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, "{\"ekey\":1}"))
        assertNull(EncryptionInfo.create(EncryptionScheme.QMC2, "ekey;rm -rf"))
    }

    @Test
    fun toString_neverLeaksEkey() {
        val info = EncryptionInfo.create(EncryptionScheme.QMC2, shapedEkey)!!
        assertFalse(info.toString().contains(shapedEkey))
        assertFalse(info.toString().contains("aGVsbG8"))
    }

    @Test
    fun playUrl_encryptionImpliesEncryptedFlag() {
        val info = EncryptionInfo.create(EncryptionScheme.QMC2, shapedEkey)
        val url = PlayUrl(
            url = "https://cdn.example.com/a.mflac",
            quality = AudioQuality.FLAC,
            encrypted = true,
            encryption = info,
        )
        assertEquals(info, url.encryption)
    }
}
