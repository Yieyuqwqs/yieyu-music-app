package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        // 金标原样：声明档全梯子逐档试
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
        // 老落雪宿主字段形态对齐：types/_types/typeUrl 必须存在
        assertTrue(info.containsKey("types"))
        assertTrue(info.containsKey("_types"))
        assertTrue(info.containsKey("typeUrl"))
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
        // 金标原样：声明档全梯子逐档试
        assertEquals(
            listOf("master", "atmos_plus", "atmos", "hires", "flac24bit", "flac", "320k", "128k"),
            LxProtocol.qualityLadder(AudioQuality.MASTER, declared),
        )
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

    @Test
    fun scriptPlayResult_regressionMatrixNeverRejectsWholeResult() {
        // 回归矩阵：url 合法时 ekey/expires/headers 类型不对只忽略该字段，
        // 绝不整份拒绝（旧白名单整份拒绝正是脚本有链却无声的根因形态）
        val url = "https://cdn.example.com/a.m4a"
        val matrix = listOf(
            """{"url":"$url","ekey":""}""" to "",
            """{"url":"$url","ekey":null}""" to null,
            """{"url":"$url","ekey":123}""" to null,
            """{"url":"$url","ekey":false}""" to null,
            """{"url":"$url","expires_in":"0"}""" to null,
            """{"url":"$url","expires_in":0}""" to null,
            """{"url":"$url","headers":"nope"}""" to null,
            """{"url":"$url","headers":{"Referer":123,"X-Ok":"1"}}""" to null,
        )
        for ((raw, expectedEkey) in matrix) {
            val result = LxProtocol.parseScriptPlayResult(raw, nowMs = 1_000L)
            assertEquals(raw, url, result.url)
            assertEquals(raw, expectedEkey, result.ekey)
            assertFalse(raw, result.encrypted)
        }
        val stringExpiry = LxProtocol.parseScriptPlayResult(
            """{"url":"$url","expires_in":"0"}""", nowMs = 1_000L,
        )
        assertNull(stringExpiry.expiresAtMs)
        val badHeaders = LxProtocol.parseScriptPlayResult(
            """{"url":"$url","headers":{"Referer":123,"X-Ok":"1"}}""", nowMs = 1_000L,
        )
        assertEquals(mapOf("X-Ok" to "1"), badHeaders.headers)
    }

    @Test
    fun scriptPlayResult_acceptsTypedFieldsAndFiltersDangerousHeaders() {
        val result = LxProtocol.parseScriptPlayResult(
            """{"url":"https://cdn.example.com/a.m4a","ekey":" abc ","expires_in":600,""" +
                """"headers":{"Referer":"https://y.qq.com/","Host":"evil.example",""" +
                """"Content-Length":"1","Range":"bytes=0-1","Connection":"close",""" +
                """"Accept-Encoding":"gzip","X-Bad":"a\r\nb"}}""",
            nowMs = 1_000L,
        )
        // ekey 原样收（不 trim 不规范化），加密判定只看非空形态
        assertEquals(" abc ", result.ekey)
        assertTrue(result.encrypted)
        assertEquals(1_000L + 600_000L, result.expiresAtMs)
        assertEquals(mapOf("Referer" to "https://y.qq.com/"), result.headers)
        // qmc2_ekey 别名（落雪系脚本形态）；ekey 在场时 ekey 优先
        assertEquals(
            "qq-key",
            LxProtocol.parseScriptPlayResult(
                """{"url":"https://cdn.example.com/a.m4a","qmc2_ekey":"qq-key"}""", 0L,
            ).ekey,
        )
        // 纯字符串老形态照常
        val plain = LxProtocol.parseScriptPlayResult("https://cdn.example.com/b.mp3", 0L)
        assertEquals("https://cdn.example.com/b.mp3", plain.url)
        assertNull(plain.ekey)
        assertFalse(plain.encrypted)
    }

    @Test
    fun scriptPlayResult_onlyUrlIsEnforced() {
        for (bad in listOf(
            """{"ekey":"abc"}""",
            """{"url":123,"ekey":"abc"}""",
            """{"url":null}""",
            "",
        )) {
            try {
                LxProtocol.parseScriptPlayResult(bad, nowMs = 0L)
                fail("url 不是合法字符串应拒绝：$bad")
            } catch (e: CustomSourceException) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
    }
}
