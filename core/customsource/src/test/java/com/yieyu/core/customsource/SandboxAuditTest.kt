package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.zip.Deflater
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 沙箱/LX 兼容审计的回归单测：每条对应一个修掉的真 bug。
 * 脚本均为本文件自写，响应均为本地 mock。
 */
class HostCryptoAuditTest {

    @Test
    fun aes_keyLengthMustMatchModeBits() {
        val data = "hello".toByteArray()
        // aes-128 配 32 字节密钥以前默默按 AES-256 算，密文与服务端对不上
        try {
            HostCrypto.aesEncrypt(data, "aes-128-cbc", ByteArray(32), ByteArray(16))
            fail("aes-128 配 32 字节密钥应报错")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("16 字节"))
        }
        val key = "0123456789abcdef0123456789abcdef".toByteArray()
        val iv = "abcdef0123456789".toByteArray()
        val encrypted = HostCrypto.aesEncrypt(data, "aes-256-cbc", key, iv)
        assertArrayEquals(data, HostCrypto.aesDecrypt(encrypted, "aes-256-cbc", key, iv))
    }

    @Test
    fun inflate_truncatedOrEmptyStreamIsRejected() {
        val plain = "hello hello hello hello".toByteArray()
        val deflated = HostCrypto.deflate(plain)
        assertArrayEquals(plain, HostCrypto.inflate(deflated))
        // 截断的流以前把半截数据当成功返回
        try {
            HostCrypto.inflate(deflated.copyOf(deflated.size - 5))
            fail("截断的 zlib 流应报错")
        } catch (e: CustomSourceException) {
            // 预期
        }
        try {
            HostCrypto.inflate(ByteArray(0))
            fail("空输入不是合法 zlib 流")
        } catch (e: CustomSourceException) {
            // 预期
        }
        // raw deflate（无 zlib 头）仍要能解
        val raw = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        val rawBytes = try {
            raw.setInput(plain)
            raw.finish()
            val buffer = ByteArray(256)
            buffer.copyOf(raw.deflate(buffer))
        } finally {
            raw.end()
        }
        assertArrayEquals(plain, HostCrypto.inflate(rawBytes))
    }

    @Test
    fun buffer_encodingsAreHonest() {
        val bytes = byteArrayOf(0xFB.toByte(), 0xFF.toByte())
        assertEquals("-_8", HostCrypto.bufferToString(bytes, "base64url"))
        assertArrayEquals(bytes, HostCrypto.bufferFrom("-_8", "base64url"))
        assertArrayEquals(bytes, HostCrypto.bufferFrom("+/8=", "base64"))
        // 缺填充的 base64 按 Node 宽容行为解
        assertArrayEquals(bytes, HostCrypto.bufferFrom("+/8", "base64"))
        assertEquals("hi", HostCrypto.bufferToString(HostCrypto.bufferFrom("hi", "utf16le"), "utf16le"))
        // Node ascii 解码掩高位
        assertEquals("i", HostCrypto.bufferToString(byteArrayOf(0xE9.toByte()), "ascii"))
        // 未知编码以前默默按 utf-8 算，现在点名
        try {
            HostCrypto.bufferToString(bytes, "gbk")
            fail("未知编码应报错")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("gbk"))
        }
        // Node hex 宽容语义：奇数截末位、非法字符对处停
        assertArrayEquals(byteArrayOf(0xAB.toByte()), HostCrypto.bufferFrom("abc", "hex"))
        assertArrayEquals(byteArrayOf(0xAB.toByte()), HostCrypto.bufferFrom("abzzcd", "hex"))
    }

    @Test
    fun handle_randomBytesAndMd5Bytes() {
        try {
            HostCrypto.handle("""{"op":"randomBytes","size":16.5}""")
            fail("randomBytes 小数长度应报错")
        } catch (e: CustomSourceException) {
            // 预期
        }
        val byText = HostCrypto.handle("""{"op":"md5","text":"abc"}""")
        val byBytes = HostCrypto.handle(
            """{"op":"md5","dataB64":"${Base64.getEncoder().encodeToString("abc".toByteArray())}"}""",
        )
        assertEquals(byText, byBytes)
        assertTrue(byText.contains("900150983cd24fb0d6963f7d28e17f72"))
    }

    @Test
    fun rsa_pkcs1PublicKeyAndOversizePlaintext() {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.genKeyPair()
        val publicKey = keyPair.public as RSAPublicKey
        // 手工拼 PKCS#1 RSAPublicKey DER（BEGIN RSA PUBLIC KEY 形态）
        fun derLength(length: Int): ByteArray = when {
            length < 0x80 -> byteArrayOf(length.toByte())
            length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
            else -> byteArrayOf(0x82.toByte(), (length shr 8).toByte(), length.toByte())
        }
        fun derInteger(value: BigInteger): ByteArray {
            val content = value.toByteArray()
            return byteArrayOf(0x02) + derLength(content.size) + content
        }
        val body = derInteger(publicKey.modulus) + derInteger(publicKey.publicExponent)
        val der = byteArrayOf(0x30) + derLength(body.size) + body
        val pem = "-----BEGIN RSA PUBLIC KEY-----\n" +
            Base64.getMimeEncoder().encodeToString(der) +
            "\n-----END RSA PUBLIC KEY-----"
        val encrypted = HostCrypto.rsaEncrypt("hi".toByteArray(), pem)
        assertEquals(128, encrypted.size)
        try {
            HostCrypto.rsaEncrypt(ByteArray(200), pem)
            fail("超长明文应点名报错")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("明文太长"))
        }
    }
}

class LxProtocolAuditTest {

    @Test
    fun parseDeclaredSources_dedupesAndCanonicalizes() {
        val inited = Json.parseToJsonElement(
            """
            {"sources":{
              "WY":{"name":"a","actions":["lyric"],"qualitys":["128k"]},
              "wy":{"name":"b","actions":["musicurl"],"qualitys":["FLAC24","hires","flac"]},
              "tx":{"name":"c","actions":["MusicUrl"],"qualitys":["320"]}
            }}
            """.trimIndent(),
        ).jsonObject
        val declared = LxProtocol.parseDeclaredSources(inited)
        assertEquals(2, declared.size)
        val wy = declared.first { it.code == "wy" }
        assertTrue("同码两份应保留能出 musicUrl 的那份", wy.supportsMusicUrl)
        // 声明词原样保留（大小写不改）：派发用脚本自己的词
        assertEquals(listOf("FLAC24", "hires", "flac"), wy.qualitys)
        assertTrue(declared.first { it.code == "tx" }.supportsMusicUrl)
    }

    @Test
    fun qualityLadder_unknownDeclaredFallsBackToRequested() {
        // 声明全是脚本自有词时原样试它的词，不派发宿主造的词
        assertEquals(
            listOf("hiresx", "unknown"),
            LxProtocol.qualityLadder(AudioQuality.HIGH, listOf("hiresx", "unknown")),
        )
        // hires 是 flac24bit 之上的独立档：只声明它时原样试它，不压扁
        assertEquals(
            listOf("hires"),
            LxProtocol.qualityLadder(AudioQuality.FLAC_24BIT, listOf("hires")),
        )
    }

    @Test
    fun validatePlayUrl_authorityForms() {
        // 下划线主机名 java.net.URI 的 host 为 null，但播放器能连，不该误杀
        assertEquals(
            "https://cdn_1.example.com/a.mp3",
            LxProtocol.validatePlayUrl("https://cdn_1.example.com/a.mp3"),
        )
        assertEquals(
            "https://[::1]:8443/a.mp3",
            LxProtocol.validatePlayUrl("https://[::1]:8443/a.mp3"),
        )
        for (bad in listOf(
            "https://cdn.example.com:99999/a.mp3",
            "https://cdn.example.com:abc/a.mp3",
            "https://cdn.example.com\\@evil.example.com/a.mp3",
            "https://cdn.example.com/" + "a".repeat(20_000),
        )) {
            try {
                LxProtocol.validatePlayUrl(bad)
                fail("应拒绝：${bad.take(60)}")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
    }

    @Test
    fun musicInfo_altIdLandsOnPlatformField() {
        val qq = Song(
            id = "mid123", title = "歌", artist = "歌手",
            source = MusicPlatform.QQ, platformAltId = "98765",
        )
        val qqInfo = LxProtocol.musicInfoJson(qq, "tx")
        assertEquals("\"mid123\"", qqInfo["songmid"].toString())
        assertEquals("\"98765\"", qqInfo["songId"].toString())

        val kugou = Song(
            id = "ABCDEF", title = "歌", artist = "歌手",
            source = MusicPlatform.KUGOU, platformAltId = "555",
        )
        val kgInfo = LxProtocol.musicInfoJson(kugou, "kg")
        assertEquals("\"555\"", kgInfo["albumAudioId"].toString())
        assertEquals("\"abcdef\"", kgInfo["hash"].toString())
    }
}

class SandboxAuditEngineTest {

    private class MockHttp(
        private val handler: suspend (SandboxRequest) -> SandboxResponse,
    ) : SandboxHttpExecutor {
        val requests = mutableListOf<SandboxRequest>()

        override suspend fun execute(request: SandboxRequest): SandboxResponse {
            val checked = SandboxHttpPolicy.validate(request, allowCleartext = false)
            synchronized(requests) { requests += checked }
            return handler(checked)
        }
    }

    private fun mockOk(): MockHttp = MockHttp { request ->
        when {
            request.url.contains("/fail") ->
                throw CustomSourceException("模拟请求失败")
            request.url.contains("/text") -> SandboxResponse(
                200, "OK", mapOf("content-type" to "text/plain"), "hello",
            )
            else -> SandboxResponse(
                200, "OK", mapOf("content-type" to "application/json"),
                """{"url":"https://cdn.example.com/song.mp3"}""",
            )
        }
    }

    private val meta = ScriptMeta(name = "审计测试源", version = "1.0.0", author = "test")
    private val song = Song(
        id = "12345", title = "测试歌", artist = "测试歌手",
        durationMs = 200_000, source = MusicPlatform.NETEASE,
    )

    private fun envelope() = LxProtocol.requestEnvelopeJson(song, "wy", "128k")

    private val initedWy = """
        lx.send('inited', { sources: { wy: {
          name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
    """.trimIndent()

    /** 回归：interval 重装取消了正在投递的 Job，clearInterval 从此停不掉它 */
    @Test
    fun sandbox_clearIntervalActuallyStops() = runBlocking {
        val script = """
            lx.on('request', () => new Promise((resolve) => {
              let count = 0
              const iv = setInterval(() => { count++ }, 15)
              setTimeout(() => {
                clearInterval(iv)
                const atClear = count
                setTimeout(() => {
                  resolve(count <= atClear + 1
                    ? 'https://cdn.example.com/stopped.mp3'
                    : 'https://cdn.example.com/interval-leak-' + count + '.mp3')
                }, 180)
              }, 120)
            }))
            $initedWy
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            assertEquals("https://cdn.example.com/stopped.mp3", sandbox.dispatchMusicUrl(envelope()))
        } finally {
            sandbox.close()
        }
    }

    /** 回归：定时器超限以前静默丢弃，脚本只能干等总超时 */
    @Test
    fun sandbox_timerOverflowThrowsCatchably() = runBlocking {
        val script = """
            let caught = false
            const ids = []
            try {
              for (let i = 0; i < 40; i++) ids.push(setTimeout(() => {}, 5000))
            } catch (e) { caught = true }
            ids.forEach((id) => clearTimeout(id))
            lx.on('request', () => Promise.resolve(caught
              ? 'https://cdn.example.com/caught.mp3'
              : 'https://cdn.example.com/not-caught.mp3'))
            $initedWy
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            assertEquals("https://cdn.example.com/caught.mp3", sandbox.dispatchMusicUrl(envelope()))
        } finally {
            sandbox.close()
        }
    }

    /** 异步初始化：顶层挂定时器、到点才 send inited */
    @Test
    fun sandbox_asyncInitViaTimer() = runBlocking {
        val script = """
            lx.on('request', () => Promise.resolve('https://cdn.example.com/timer-init.mp3'))
            setTimeout(() => { $initedWy }, 120)
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            val outcome = sandbox.initialize()
            assertEquals(setOf("wy"), outcome.declaredSources.map { it.code }.toSet())
            assertEquals(
                "https://cdn.example.com/timer-init.mp3",
                sandbox.dispatchMusicUrl(envelope()),
            )
        } finally {
            sandbox.close()
        }
    }

    /**
     * 回归：与本次解析无关的后台请求回调抛错，以前会直接把
     * resultDeferred 判失败，handler 明明能正常返回直链也被打死。
     */
    @Test
    fun sandbox_backgroundCallbackErrorDoesNotFailDispatch() = runBlocking {
        val script = """
            lx.on('request', async () => {
              await new Promise((resolve) => setTimeout(resolve, 250))
              return 'https://cdn.example.com/survived.mp3'
            })
            lx.request('https://api.example.com/fail', () => {
              throw new Error('后台回调炸了')
            })
            $initedWy
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            assertEquals("https://cdn.example.com/survived.mp3", sandbox.dispatchMusicUrl(envelope()))
        } finally {
            sandbox.close()
        }
    }

    /** 回归：close 后再 initialize 以前会泄漏全局引擎门，后续会话全死锁 */
    @Test
    fun sandbox_initializeAfterCloseDoesNotLeakGate() = runBlocking {
        val script = """
            lx.on('request', () => Promise.resolve('https://cdn.example.com/ok.mp3'))
            $initedWy
        """.trimIndent()
        val closedFirst = QuickJsSandbox(script, meta, mockOk())
        closedFirst.close()
        try {
            closedFirst.initialize()
            fail("已关闭的会话不应能初始化")
        } catch (e: CustomSourceException) {
            // 预期
        }
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            assertEquals("https://cdn.example.com/ok.mp3", sandbox.dispatchMusicUrl(envelope()))
            try {
                sandbox.dispatchMusicUrl(envelope())
                fail("同一会话不应能派发第二次")
            } catch (e: CustomSourceException) {
                // 预期
            }
        } finally {
            sandbox.close()
        }
    }

    /** fetch/Buffer/URLSearchParams/zlib 的兼容回归合集 */
    @Test
    fun sandbox_fetchBufferCompat() = runBlocking {
        val http = mockOk()
        val script = """
            lx.on('request', async () => {
              const buf = lx.utils.buffer.from('hello world')
              if (buf.slice(1, 5).toString('hex') !== '656c6c6f') {
                throw new Error('slice hex wrong: ' + buf.slice(1, 5).toString('hex'))
              }
              if (buf.subarray(0, 5).toString() !== 'hello') {
                throw new Error('subarray toString wrong')
              }
              const resp = await fetch('https://api.example.com/text')
              if ((await resp.text()) !== 'hello') throw new Error('fetch text wrong')
              const resp2 = await fetch('https://api.example.com/text')
              const bytes = new Uint8Array(await resp2.arrayBuffer())
              if (Array.prototype.join.call(bytes, ',') !== '104,101,108,108,111') {
                throw new Error('fetch arrayBuffer wrong: ' + bytes)
              }
              await fetch('https://api.example.com/submit', {
                method: 'POST', body: new URLSearchParams({ a: '1' }),
              })
              const caught = await lx.utils.zlib
                .inflate(lx.utils.buffer.from('not zlib'))
                .then(() => 'no', () => 'yes')
              if (caught !== 'yes') throw new Error('zlib inflate should reject')
              return 'https://cdn.example.com/compat.mp3'
            })
            $initedWy
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, http)
        try {
            sandbox.initialize()
            assertEquals("https://cdn.example.com/compat.mp3", sandbox.dispatchMusicUrl(envelope()))
            val submit = http.requests.first { it.url.contains("/submit") }
            assertEquals("a=1", submit.body)
        } finally {
            sandbox.close()
        }
    }

    /**
     * 回归：脚本取消了请求却不发 inited，探活以前为已取消的请求
     * 干等到请求回来/总超时；取消通知宿主后应按宽限快速判定。
     */
    @Test
    fun sandbox_cancelledRequestDoesNotBlockProbe() = runBlocking {
        val slowHttp = MockHttp {
            delay(4_000L)
            SandboxResponse(200, "OK", emptyMap(), "{}")
        }
        val script = """
            lx.on('request', () => Promise.resolve('https://cdn.example.com/x.mp3'))
            const cancel = lx.request('https://api.example.com/slow', () => {})
            cancel()
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, slowHttp)
        val startedAt = System.currentTimeMillis()
        try {
            sandbox.initialize()
            fail("没发 inited 应探活失败")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("没发送"))
            assertTrue(
                "探活耗时 ${System.currentTimeMillis() - startedAt}ms，不应等已取消的请求",
                System.currentTimeMillis() - startedAt < 2_500L,
            )
        } finally {
            sandbox.close()
        }
    }
}
