package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.EncryptionScheme
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LxProtocolTest {

    @Test
    fun codeOf_mapsKnownPlatformsOnly() {
        assertEquals("wy", LxProtocol.codeOf(MusicPlatform.NETEASE))
        assertEquals("tx", LxProtocol.codeOf(MusicPlatform.QQ))
        assertEquals("kg", LxProtocol.codeOf(MusicPlatform.KUGOU))
        assertEquals("kw", LxProtocol.codeOf(MusicPlatform.KUWO))
        assertEquals(null, LxProtocol.codeOf(MusicPlatform.BILIBILI))
        assertEquals(null, LxProtocol.codeOf(MusicPlatform.QISHUI))
    }

    @Test
    fun qualityLadder_downgradesWithinDeclared() {
        assertEquals(
            listOf("flac", "320k", "128k"),
            LxProtocol.qualityLadder(AudioQuality.FLAC, listOf("128k", "320k", "flac", "flac24bit")),
        )
        assertEquals(
            listOf("128k"),
            LxProtocol.qualityLadder(AudioQuality.FLAC, listOf("128k")),
        )
        // 没声明 qualitys 的老脚本：按请求档试一次
        assertEquals(
            listOf("320k"),
            LxProtocol.qualityLadder(AudioQuality.HIGH, emptyList()),
        )
        // 声明全比请求高：用最低声明档试，不直接放弃
        assertEquals(
            listOf("flac24bit"),
            LxProtocol.qualityLadder(AudioQuality.STANDARD, listOf("flac24bit")),
        )
    }

    @Test
    fun musicInfo_carriesIdFormsAndMetadata() {
        val song = Song(
            id = "ABC123",
            title = "歌",
            artist = "歌手",
            album = "专辑",
            coverUrl = "https://img.example.com/a.jpg",
            durationMs = 185_000,
            source = MusicPlatform.KUGOU,
        )
        val info = LxProtocol.musicInfoJson(song, "kg")
        assertEquals("abc123", info["hash"]?.toString()?.trim('"'))
        assertEquals("03:05", info["interval"]?.toString()?.trim('"'))
        assertEquals("歌", info["name"]?.toString()?.trim('"'))
    }

    @Test
    fun parseDeclaredSources_readsQualitysAndQualities() {
        val inited = Json.parseToJsonElement(
            """
            {"sources":{
              "wy":{"name":"网易","type":"music","actions":["musicUrl"],"qualitys":["128k","flac"]},
              "tx":{"name":"QQ","type":"music","actions":["musicUrl","lyric"],"qualities":["320k"]}
            }}
            """.trimIndent(),
        ).jsonObject
        val declared = LxProtocol.parseDeclaredSources(inited)
        assertEquals(2, declared.size)
        assertEquals(listOf("128k", "flac"), declared.first { it.code == "wy" }.qualitys)
        assertEquals(listOf("320k"), declared.first { it.code == "tx" }.qualitys)
        assertTrue(declared.all { it.supportsMusicUrl })
    }


    @Test
    fun qualityLadder_declaredWordsVerbatimMasterAtmosHires() {
        val declared = listOf(
            "master", "atmos_plus", "atmos", "hires",
            "flac24bit", "flac", "320k", "128k",
        )
        assertEquals(declared, LxProtocol.qualityLadder(AudioQuality.MASTER, declared))
        assertEquals(
            listOf("flac24bit", "flac", "320k", "128k"),
            LxProtocol.qualityLadder(AudioQuality.FLAC_24BIT, declared),
        )
        assertEquals("master", LxProtocol.qualityWord(AudioQuality.MASTER))
        assertEquals(
            AudioQuality.MASTER,
            LxProtocol.qualityOf("atmos_plus", AudioQuality.STANDARD),
        )
    }

    @Test
    fun resolveReturnedUrl_relativeAgainstScriptGateway() {
        val base = "http://127.0.0.1:1101/api/v0/url/wy/12345/flac"
        assertEquals(
            "http://127.0.0.1:1101/api/v1/file/abc.mp3",
            LxProtocol.resolveReturnedUrl("/api/v1/file/abc.mp3", base),
        )
        assertEquals(
            "http://cdn.example.com/a.mp3",
            LxProtocol.resolveReturnedUrl("//cdn.example.com/a.mp3", base),
        )
        assertEquals(
            "https://cdn.example.com/a.mp3",
            LxProtocol.resolveReturnedUrl("https://cdn.example.com/a.mp3", base),
        )
        for (bad in listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "https://user:pass@cdn.example.com/a.mp3",
            "/er/error.mp3",
            "not a url",
            "",
        )) {
            try {
                LxProtocol.resolveReturnedUrl(bad, base)
                fail("应拒绝：$bad")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
    }

    @Test
    fun validatePlayUrl_rejectsNonHttpAndPlaceholders() {
        assertEquals(
            "https://cdn.example.com/a.mp3",
            LxProtocol.validatePlayUrl(" https://cdn.example.com/a.mp3 "),
        )
        for (bad in listOf(
            "",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "https://user:pass@cdn.example.com/a.mp3",
            "https://cdn.example.com/er/error.mp3",
            "not a url",
        )) {
            try {
                LxProtocol.validatePlayUrl(bad)
                fail("应拒绝：$bad")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
    }

}

class ScriptHeaderTest {

    @Test
    fun parseMeta_readsHeaderComment() {
        val script = """
            /**
             * @name 测试音源
             * @description 一个自写测试脚本
             * @version 1.2.3
             * @author tester
             * @homepage https://example.com
             */
            const x = '@version 9.9.9'
        """.trimIndent()
        val meta = ScriptHeader.parseMeta(script, "兜底名")
        assertEquals("测试音源", meta.name)
        assertEquals("1.2.3", meta.version)
        assertEquals("tester", meta.author)
    }

    @Test
    fun parseMeta_fallsBackWhenNoHeader() {
        val meta = ScriptHeader.parseMeta("console.log(1)", "文件名")
        assertEquals("文件名", meta.name)
    }

    @Test
    fun normalizeImported_rejectsEmptyAndOversize() {
        try {
            ScriptHeader.normalizeImported("  ")
            fail("空脚本应被拒绝")
        } catch (e: CustomSourceException) {
            // 预期
        }
        try {
            ScriptHeader.normalizeImported("x".repeat(SandboxLimits.MAX_SCRIPT_BYTES + 1))
            fail("超大脚本应被拒绝")
        } catch (e: CustomSourceException) {
            // 预期
        }
    }

    @Test
    fun normalizeImported_decodesGz() {
        val plain = "console.log('hi')"
        val compressed = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(plain.toByteArray()) }
        }.toByteArray()
        val encoded = "gz_" + java.util.Base64.getEncoder().encodeToString(compressed)
        assertEquals(plain, ScriptHeader.normalizeImported(encoded))
    }

    @Test
    fun decodeImportedBytes_utf16AndGbkAndBinary() {
        val script = "/** @name 编码测试 */\nconsole.log('中文')"
        // Windows 记事本 UTF-16LE（带 BOM）
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            script.toByteArray(Charsets.UTF_16LE)
        assertTrue(ScriptHeader.decodeImportedBytes(utf16).contains("编码测试"))
        // GBK 存的中文注释：严格 UTF-8 失败后 GB18030 兜底
        val gbk = script.toByteArray(java.nio.charset.Charset.forName("GBK"))
        assertTrue(ScriptHeader.decodeImportedBytes(gbk).contains("编码测试"))
        // 纯二进制两种都解不开：报错点名编码，不产出乱码脚本
        try {
            ScriptHeader.decodeImportedBytes(byteArrayOf(0x00, 0x9F.toByte(), 0xFF.toByte(), 0x01))
            fail("二进制内容应被拒绝")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("编码"))
        }
    }

    @Test
    fun normalizeImported_stripsBomAndShebang() {
        assertEquals(
            "console.log(1)",
            ScriptHeader.normalizeImported("\uFEFF  #!/usr/bin/env node\nconsole.log(1)"),
        )
    }

    @Test
    fun parseMeta_skipsLicenseCommentBeforeHeader() {
        val script = """
            /* Copyright someone, MIT license */
            /**
             * @name 真正的音源名
             * @version 2.0.0
             */
            console.log(1)
        """.trimIndent()
        val meta = ScriptHeader.parseMeta(script, "兜底名")
        assertEquals("真正的音源名", meta.name)
        assertEquals("2.0.0", meta.version)
    }

    // ---- musicUrl 结果白名单 {url,qmc2_ekey,expires_in} ----
    // ekey fixture 为形态构造（Base64 字符集/长度形态真实，内容非真实
    // 密钥）：本地无真实 QQ ekey 样本，未实证，见 EncryptionInfoTest。

    @Test
    fun parseMusicUrlResult_plainStringCompat() {
        val result = LxProtocol.parseMusicUrlResult("https://cdn.example.com/a.mp3")
        assertEquals("https://cdn.example.com/a.mp3", result.url)
        assertFalse(result.encrypted)
        assertEquals(null, result.encryption)
        assertEquals(null, result.expiresInSec)
    }

    @Test
    fun parseMusicUrlResult_whitelistObject() {
        val result = LxProtocol.parseMusicUrlResult(
            "{\"url\":\"https://cdn.example.com/a.mflac\"," +
                "\"qmc2_ekey\":\"aGVsbG8rd29ybGQ=\",\"expires_in\":3600," +
                "\"cookie\":\"should-not-pass\"}",
        )
        assertEquals("https://cdn.example.com/a.mflac", result.url)
        assertTrue(result.encrypted)
        assertEquals(EncryptionScheme.QMC2, result.encryption?.scheme)
        assertEquals("aGVsbG8rd29ybGQ=", result.encryption?.ekey)
        assertEquals(3600L, result.expiresInSec)
    }

    @Test
    fun parseMusicUrlResult_absentEquivalentEkeyIsPlaintext() {
        // 脚本没加密时 ekey 字段的缺席等价形态：空串/null/false/"null"
        // 都是「没有 ekey」，url 照常明文通过，绝不陪葬整份拒绝
        // （7f5375e 白名单回归：脚本能解析放不出来）。
        for (raw in listOf(
            "{\"url\":\"https://cdn.example.com/a.mp3\",\"qmc2_ekey\":\"\"}",
            "{\"url\":\"https://cdn.example.com/a.mp3\",\"qmc2_ekey\":\"  \"}",
            "{\"url\":\"https://cdn.example.com/a.mp3\",\"qmc2_ekey\":null}",
            "{\"url\":\"https://cdn.example.com/a.mp3\",\"qmc2_ekey\":false}",
            "{\"url\":\"https://cdn.example.com/a.mp3\",\"qmc2_ekey\":\"null\"}",
            "{\"url\":\"https://cdn.example.com/a.mp3\",\"qmc2_ekey\":\"NULL\"}",
            "{\"url\":\"https://cdn.example.com/a.mp3\"}",
        )) {
            val result = LxProtocol.parseMusicUrlResult(raw)
            assertEquals("https://cdn.example.com/a.mp3", result.url)
            assertFalse("缺席等价 ekey 应明文: $raw", result.encrypted)
            assertEquals(null, result.encryption)
        }
    }

    @Test
    fun parseMusicUrlResult_badNonEmptyEkeyKeepsUrlAsEncrypted() {
        // 非空坏 ekey 对齐网关 IKUN 口径：encrypted=true、
        // encryption=null，url 保留走加密兜底——不整份拒绝，
        // 也不静默降明文截停明文通道。
        for (raw in listOf(
            "{\"url\":\"https://cdn.example.com/a.mflac\",\"qmc2_ekey\":\"not base64!\"}",
            "{\"url\":\"https://cdn.example.com/a.mflac\",\"qmc2_ekey\":123}",
            "{\"url\":\"https://cdn.example.com/a.mflac\",\"qmc2_ekey\":true}",
            "{\"url\":\"https://cdn.example.com/a.mflac\",\"qmc2_ekey\":{}}",
            "{\"url\":\"https://cdn.example.com/a.mflac\",\"qmc2_ekey\":[]}",
            "{\"url\":\"https://cdn.example.com/a.mflac\",\"qmc2_ekey\":\"" +
                "A".repeat(4097) + "\"}",
        )) {
            val result = LxProtocol.parseMusicUrlResult(raw)
            assertEquals("https://cdn.example.com/a.mflac", result.url)
            assertTrue("非空坏 ekey 应标加密: $raw", result.encrypted)
            assertEquals(null, result.encryption)
        }
    }

    @Test
    fun parseMusicUrlResult_expiresInNormalizedOrDroppedNeverRejected() {
        // expires_in 是附属信息：字符串数字归一，无效只丢字段，
        // 永不让 url 陪葬（'3600'/0/null 都是真实脚本形态）。
        val cases = listOf(
            "\"3600\"" to 3600L,
            "3600" to 3600L,
            "\" 3600 \"" to 3600L,
            "0" to null,
            "-5" to null,
            "null" to null,
            "false" to null,
            "\"soon\"" to null,
            "\"0\"" to null,
            "999999999" to null,
            "3600.5" to null,
            "true" to null,
            "{}" to null,
        )
        for ((field, expected) in cases) {
            val result = LxProtocol.parseMusicUrlResult(
                "{\"url\":\"https://cdn.example.com/a.mp3\",\"expires_in\":$field}",
            )
            assertEquals("https://cdn.example.com/a.mp3", result.url)
            assertEquals("expires_in=$field", expected, result.expiresInSec)
            assertFalse(result.encrypted)
        }
    }

    @Test
    fun parseMusicUrlResult_missingUrlRejected() {
        for (raw in listOf(
            "{\"qmc2_ekey\":\"aGVsbG8=\"}",
            "{\"url\":123}",
            "{\"url\":true}",
            "{\"url\":null}",
            "{\"url\":\"  \"}",
            "{\"url\":{}}",
        )) {
            try {
                LxProtocol.parseMusicUrlResult(raw)
                fail("缺合法 url 应拒绝: $raw")
            } catch (e: CustomSourceException) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
    }

    // ---- updateAlert 的 updateUrl 格式/长度校验 ----

    @Test
    fun sanitizeUpdateUrl_acceptsHttpAndHttps() {
        assertEquals(
            "https://example.com/source.js",
            LxProtocol.sanitizeUpdateUrl(" https://example.com/source.js "),
        )
        assertEquals(
            "http://example.com/a?b=1",
            LxProtocol.sanitizeUpdateUrl("http://example.com/a?b=1"),
        )
        assertEquals("", LxProtocol.sanitizeUpdateUrl(null))
        assertEquals("", LxProtocol.sanitizeUpdateUrl("  "))
    }

    @Test
    fun sanitizeUpdateUrl_rejectsBadShapes() {
        for (bad in listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "https://user:pass@example.com/a.js",
            "https://exa mple.com/a.js",
            "https:///no-host",
            "example.com/no-scheme.js",
            "https://example.com/" + "a".repeat(2048),
        )) {
            assertEquals("应拒绝: $bad", "", LxProtocol.sanitizeUpdateUrl(bad))
        }
    }
}
