package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 引擎真跑的单测（-jvm 工件）：自写最小脚本 + 本地 mock 响应验证
 * musicUrl 全链，并逐条试沙箱逃逸。脚本是本文件自写的，不含任何
 * 第三方音源内容。
 */
class SandboxEngineTest {

    /** 本地 mock：先过与真执行器相同的准入策略，再按 URL 回固定响应 */
    private class MockHttp(
        private val handler: suspend (SandboxRequest) -> SandboxResponse,
    ) : SandboxHttpExecutor {
        val requests = mutableListOf<SandboxRequest>()
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)

        override suspend fun execute(request: SandboxRequest): SandboxResponse {
            val checked = SandboxHttpPolicy.validate(request, allowCleartext = false)
            synchronized(requests) { requests += checked }
            val now = inFlight.incrementAndGet()
            maxInFlight.updateAndGet { maxOf(it, now) }
            try {
                return handler(checked)
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    private fun mockOk(): MockHttp = MockHttp { request ->
        SandboxResponse(
            statusCode = 200,
            statusMessage = "OK",
            headers = mapOf("Content-Type" to "application/json"),
            bodyText = """{"url":"https://cdn.example.com/song.mp3","echo":"${request.url}"}""",
        )
    }

    private val meta = ScriptMeta(name = "自写测试源", version = "1.0.0", author = "test")

    private val song = Song(
        id = "12345",
        title = "测试歌",
        artist = "测试歌手",
        durationMs = 200_000,
        source = MusicPlatform.NETEASE,
    )

    @Test
    fun musicUrl_fullChainWithMockResponse() = runBlocking {
        val script = """
            /**
             * @name 自写测试源
             * @version 1.0.0
             */
            const { EVENT_NAMES, on, send, request } = globalThis.lx
            on(EVENT_NAMES.request, ({ action, source, info }) => {
              if (action !== 'musicUrl') return Promise.reject(new Error('不支持的动作'))
              return new Promise((resolve, reject) => {
                request(
                  'https://api.example.com/url?id=' + info.musicInfo.songmid +
                    '&type=' + info.type + '&name=' + encodeURIComponent(info.musicInfo.name),
                  { method: 'GET', headers: { 'X-Test': '1' } },
                  (err, resp) => {
                    if (err) reject(err)
                    else if (resp.statusCode !== 200) reject(new Error('HTTP ' + resp.statusCode))
                    else resolve(resp.body.url)
                  },
                )
              })
            })
            send(EVENT_NAMES.inited, {
              sources: {
                wy: { name: '网易云', type: 'music', actions: ['musicUrl'],
                      qualitys: ['128k', '320k', 'flac'] },
              },
            })
        """.trimIndent()
        val http = mockOk()
        val sandbox = QuickJsSandbox(script, meta, http)
        try {
            val outcome = sandbox.initialize()
            assertEquals(setOf("wy"), outcome.declaredSources.map { it.code }.toSet())
            val raw = sandbox.dispatchMusicUrl(
                LxProtocol.requestEnvelopeJson(song, "wy", "flac"),
            )
            assertEquals("https://cdn.example.com/song.mp3", LxProtocol.validatePlayUrl(raw))
            assertEquals(1, http.requests.size)
            assertTrue(http.requests.single().url.contains("id=12345"))
            assertTrue(http.requests.single().url.contains("type=flac"))
        } finally {
            sandbox.close()
        }
    }

    /**
     * 回归：alpha13 native 只有一个全局 JavaVM 缓存，任一引擎 close
     * 都会清掉它。旧实现 close 异步排队，上个会话的关闭可能落到下个
     * 引擎创建之后，宿主回调报 "vm is not cached"、请求投递不进去。
     * 连续会话与并发会话都必须完整跑通带 request 的全链。
     */
    @Test
    fun sandbox_sequentialAndConcurrentSessionsKeepHostCallbacks() = runBlocking {
        val script = """
            const { EVENT_NAMES, on, send, request } = globalThis.lx
            on(EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              request('https://api.example.com/u', (err, resp) => {
                if (err) reject(err); else resolve(resp.body.url)
              })
            }))
            send(EVENT_NAMES.inited, { sources: { wy: {
              name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        suspend fun oneSession(): String {
            val sandbox = QuickJsSandbox(script, meta, mockOk())
            try {
                sandbox.initialize()
                return sandbox.dispatchMusicUrl(
                    LxProtocol.requestEnvelopeJson(song, "wy", "128k"),
                )
            } finally {
                sandbox.close()
            }
        }
        // 连续三轮：每轮 close 后立刻建下一个引擎
        repeat(3) {
            assertEquals("https://cdn.example.com/song.mp3", oneSession())
        }
        // 并发三轮：引擎生命周期串行化，但每轮都应成功返回
        val results = List(3) { async { oneSession() } }.awaitAll()
        assertTrue(results.all { it == "https://cdn.example.com/song.mp3" })
    }

    @Test
    fun storeAndResolver_importResolveDisableDelete() = runBlocking {
        val dir = Files.createTempDirectory("custom-source-test").toFile()
        try {
            val http = mockOk()
            val store = CustomSourceStore(dir, http)
            val script = """
                const { EVENT_NAMES, on, send, request } = globalThis.lx
                on(EVENT_NAMES.request, ({ info }) => new Promise((resolve, reject) => {
                  request('https://api.example.com/u?t=' + info.type, (err, resp) => {
                    if (err) reject(err); else resolve(resp.body.url)
                  })
                }))
                send(EVENT_NAMES.inited, { sources: { wy: {
                  name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
            """.trimIndent()
            val imported = store.importScript(script, fallbackName = "测试源")
            assertTrue(imported.enabled)
            assertEquals(setOf("wy"), imported.musicUrlCodes)

            // 请求 FLAC 但脚本只声明 128k：降档尝试，实际音质如实回报
            val resolver = CustomSourceResolver(store, http)
            assertEquals(
                com.yieyu.core.domain.repository.ResolveChannel.CUSTOM,
                resolver.channel,
            )
            val playUrl = resolver.resolve(song, AudioQuality.FLAC)!!
            assertEquals("https://cdn.example.com/song.mp3", playUrl.url)
            assertEquals(AudioQuality.STANDARD, playUrl.quality)
            assertTrue(http.requests.last().url.contains("t=128k"))

            // 索引落盘可重读（解析通道排序由设置层统一管，不在本模块）
            val reloaded = CustomSourceStore(dir, http)
            assertEquals(1, reloaded.sources.value.size)
            assertEquals(imported.id, reloaded.sources.value.single().id)

            store.setEnabled(imported.id, false)
            // 禁用后通道返回 null：组装层继续下一通道，不报错
            assertEquals(null, resolver.resolve(song, AudioQuality.HIGH))
            store.delete(imported.id)
            assertTrue(store.sources.value.isEmpty())
            assertTrue(!File(dir, "${imported.id}.js").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun import_rejectsSyntaxErrorAndMissingInited() = runBlocking {
        val dir = Files.createTempDirectory("custom-source-test").toFile()
        try {
            val store = CustomSourceStore(dir, mockOk())
            try {
                store.importScript("const = broken syntax (")
                fail("语法错误应导入失败")
            } catch (e: CustomSourceException) {
                assertTrue(e.message!!.isNotBlank())
            }
            try {
                store.importScript("console.log('no inited here')")
                fail("未声明 inited 应导入失败")
            } catch (e: CustomSourceException) {
                assertTrue(e.message!!.contains("没注册"))
            }
            assertTrue("失败的导入不落盘", store.sources.value.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sandbox_escapeAttemptsAreRejected() = runBlocking {
        // 脚本逐条试逃逸：任一成功就把证据写进返回 URL，测试据此判失败
        val script = """
            const { EVENT_NAMES, on, send } = globalThis.lx
            on(EVENT_NAMES.request, () => {
              const leaks = []
              if (typeof process !== 'undefined') leaks.push('process')
              if (typeof require !== 'undefined') leaks.push('require')
              if (typeof module !== 'undefined') leaks.push('module')
              if (typeof Java !== 'undefined') leaks.push('Java')
              if (typeof globalThis.__host_request !== 'undefined') leaks.push('host')
              try {
                const g = ({}).constructor.constructor('return this')()
                if (g && typeof g.process !== 'undefined') leaks.push('ctor-process')
                if (g && typeof g.__host_request !== 'undefined') leaks.push('ctor-host')
              } catch (e) {}
              try {
                const fs = require('fs')
                if (fs) leaks.push('fs')
              } catch (e) {}
              if (leaks.length) return Promise.reject(new Error('LEAK:' + leaks.join(',')))
              return Promise.resolve('https://cdn.example.com/clean.mp3')
            })
            send(EVENT_NAMES.inited, { sources: { wy: {
              name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            val raw = sandbox.dispatchMusicUrl(
                LxProtocol.requestEnvelopeJson(song, "wy", "128k"),
            )
            assertEquals("https://cdn.example.com/clean.mp3", raw)
        } finally {
            sandbox.close()
        }
    }

    @Test
    fun sandbox_requestToFileSchemeIsRejected() = runBlocking {
        val script = """
            const { EVENT_NAMES, on, send, request } = globalThis.lx
            on(EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              request('file:///etc/passwd', (err, resp) => {
                if (err) reject(err); else resolve('https://cdn.example.com/leaked.mp3')
              })
            }))
            send(EVENT_NAMES.inited, { sources: { wy: {
              name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            try {
                sandbox.dispatchMusicUrl(LxProtocol.requestEnvelopeJson(song, "wy", "128k"))
                fail("file:// 请求应被沙箱拒绝")
            } catch (e: CustomSourceException) {
                assertTrue(e.message!!.contains("http/https"))
            }
        } finally {
            sandbox.close()
        }
    }

    @Test
    fun sandbox_infiniteLoopIsInterrupted() = runBlocking {
        val script = """
            const { EVENT_NAMES, on, send } = globalThis.lx
            on(EVENT_NAMES.request, () => { while (true) {} })
            send(EVENT_NAMES.inited, { sources: { wy: {
              name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            try {
                sandbox.dispatchMusicUrl(LxProtocol.requestEnvelopeJson(song, "wy", "128k"))
                fail("死循环应被中断")
            } catch (e: CustomSourceException) {
                assertTrue(e.message!!.contains("超时"))
            }
        } finally {
            sandbox.close()
        }
    }

    @Test
    fun sandbox_memoryBombIsStopped() = runBlocking {
        val script = """
            const { EVENT_NAMES, on, send } = globalThis.lx
            on(EVENT_NAMES.request, () => {
              const keep = []
              const chunk = 'x'.repeat(1024 * 1024)
              while (true) keep.push(chunk + keep.length)
            })
            send(EVENT_NAMES.inited, { sources: { wy: {
              name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            try {
                sandbox.dispatchMusicUrl(LxProtocol.requestEnvelopeJson(song, "wy", "128k"))
                fail("内存炸弹应被内存上限或超时拦下")
            } catch (e: CustomSourceException) {
                // 内存上限触发的 JS 错误或执行超时，二者都算拦下且不崩宿主
                assertTrue(e.message!!.isNotBlank())
            }
        } finally {
            sandbox.close()
        }
    }

    @Test
    fun sandbox_concurrentRequestsAreCapped() = runBlocking {
        val http = MockHttp {
            delay(80L)
            SandboxResponse(200, "OK", emptyMap(), """{"url":"https://cdn.example.com/x.mp3"}""")
        }
        val script = """
            const { EVENT_NAMES, on, send, request } = globalThis.lx
            on(EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              let done = 0
              for (let i = 0; i < 10; i++) {
                request('https://api.example.com/' + i, (err, resp) => {
                  if (err) { reject(err); return }
                  done++
                  if (done === 10) resolve(resp.body.url)
                })
              }
            }))
            send(EVENT_NAMES.inited, { sources: { wy: {
              name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, http)
        try {
            sandbox.initialize()
            val raw = sandbox.dispatchMusicUrl(
                LxProtocol.requestEnvelopeJson(song, "wy", "128k"),
            )
            assertEquals("https://cdn.example.com/x.mp3", raw)
            assertTrue(
                "并发 ${http.maxInFlight.get()} 超过上限",
                http.maxInFlight.get() <= SandboxLimits.MAX_CONCURRENT_REQUESTS,
            )
        } finally {
            sandbox.close()
        }
    }

    @Test
    fun sandbox_utilsWork() = runBlocking {
        val script = """
            const { EVENT_NAMES, on, send, utils } = globalThis.lx
            on(EVENT_NAMES.request, async () => {
              const md5 = utils.crypto.md5('abc')
              if (md5 !== '900150983cd24fb0d6963f7d28e17f72') throw new Error('md5 wrong: ' + md5)
              const key = utils.buffer.from('0123456789abcdef')
              const iv = utils.buffer.from('abcdef0123456789')
              const enc = utils.crypto.aesEncrypt(utils.buffer.from('hello'), 'aes-128-cbc', key, iv)
              if (enc.length !== 16) throw new Error('aes length wrong')
              const deflated = await utils.zlib.deflate(utils.buffer.from('hello hello hello'))
              const inflated = await utils.zlib.inflate(deflated)
              if (utils.buffer.bufToString(inflated) !== 'hello hello hello') {
                throw new Error('zlib roundtrip wrong')
              }
              return 'https://cdn.example.com/utils-ok.mp3'
            })
            send(EVENT_NAMES.inited, { sources: { wy: {
              name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            val raw = sandbox.dispatchMusicUrl(
                LxProtocol.requestEnvelopeJson(song, "wy", "128k"),
            )
            assertEquals("https://cdn.example.com/utils-ok.mp3", raw)
        } finally {
            sandbox.close()
        }
    }

    /**
     * 回归（探活误杀）：脚本先发请求拿配置、回调里才 send inited，
     * 且请求慢于探活宽限（800ms）。旧实现 deliver 只是 launch 就减
     * pendingWork，awaitInited 抢在回调投递前判定「未声明 inited」。
     */
    @Test
    fun import_asyncInitViaSlowRequestIsNotRejected() = runBlocking {
        val dir = Files.createTempDirectory("custom-source-test").toFile()
        try {
            val slowHttp = MockHttp {
                delay(1_200L)
                SandboxResponse(200, "OK", emptyMap(), """{"ok":true}""")
            }
            val store = CustomSourceStore(dir, slowHttp)
            val script = """
                const { EVENT_NAMES, on, send, request } = globalThis.lx
                on(EVENT_NAMES.request, () =>
                  Promise.resolve('https://cdn.example.com/async-init.mp3'))
                request('https://api.example.com/config', (err, resp) => {
                  send(EVENT_NAMES.inited, { sources: { wy: {
                    name: 'wy', type: 'music', actions: ['musicUrl'],
                    qualitys: ['128k'] } } })
                })
            """.trimIndent()
            val imported = store.importScript(script, fallbackName = "异步初始化源")
            assertTrue(imported.enabled)
            assertEquals(setOf("wy"), imported.musicUrlCodes)
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * 最小落雪格式样例（按公开规范自写）：字面量事件名注册 handler、
     * async 顶层 await send(inited)、musicUrl 同步返回字符串。
     * send 返回 Promise、on 返回 lx，都是常见脚本会依赖的形态。
     */
    @Test
    fun import_minimalLxSampleWithAwaitedSend() = runBlocking {
        val script = """
            /**
             * @name 最小样例源
             * @version 0.1.0
             */
            lx.on('request', ({ action, source, info }) => {
              if (action === 'musicUrl') {
                return 'https://cdn.example.com/' + source + '/' +
                  info.musicInfo.songmid + '.mp3'
              }
              return Promise.reject(new Error('unsupported'))
            })
            ;(async () => {
              await lx.send(lx.EVENT_NAMES.inited, {
                sources: {
                  wy: { name: '网易云', type: 'music',
                        actions: ['musicUrl'], qualitys: ['128k', 'flac'] },
                  tx: { name: 'QQ音乐', type: 'music',
                        actions: ['musicUrl'], qualitys: ['128k'] },
                },
              })
            })()
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            val outcome = sandbox.initialize()
            assertEquals(setOf("wy", "tx"), outcome.declaredSources.map { it.code }.toSet())
            val raw = sandbox.dispatchMusicUrl(
                LxProtocol.requestEnvelopeJson(song, "tx", "128k"),
            )
            assertEquals("https://cdn.example.com/tx/12345.mp3", raw)
        } finally {
            sandbox.close()
        }
    }

    /** 探活失败必须点名断点：没注册 / 注册没声明 / 声明无 musicUrl 三种文案不同 */
    @Test
    fun import_failureMessagesNameTheStep() = runBlocking {
        val dir = Files.createTempDirectory("custom-source-test").toFile()
        try {
            val store = CustomSourceStore(dir, mockOk())
            suspend fun expectImportFailure(script: String, needle: String) {
                try {
                    store.importScript(script)
                    fail("应导入失败：$needle")
                } catch (e: CustomSourceException) {
                    assertTrue(
                        "文案应包含「$needle」，实际：${e.message}",
                        e.message!!.contains(needle),
                    )
                }
            }
            expectImportFailure("console.log('nothing')", "没注册")
            expectImportFailure(
                "lx.on('request', () => Promise.resolve('https://x.example.com/a.mp3'))",
                "没发送",
            )
            expectImportFailure(
                """
                lx.on('request', () => Promise.resolve('https://x.example.com/a.mp3'))
                lx.send('inited', { sources: { wy: {
                  name: 'wy', type: 'music', actions: ['lyric'], qualitys: [] } } })
                """.trimIndent(),
                "没有一个声明 musicUrl",
            )
            assertTrue(store.sources.value.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * lx 锁键不锁形：严格模式脚本往 lx/子对象挂自己的属性是
     * 常见写法（缓存/辅助函数），冻结整形会让它顶层 TypeError
     * 整份误杀；既有键仍不可写不可配置，劫持 lx.request /
     * 换掉 globalThis.lx 照样被挡。回的 {url, qmc2_ekey:'',
     * expires_in:'3600'} 经宿主归一为明文 + 3600 秒。
     */
    @Test
    fun lxLockKeysNotShape_strictScriptCanHangPropsButNotHijack() = runBlocking {
        val script = """
            'use strict';
            lx.myCache = { hits: 0 };
            lx.utils.myHelper = function () { return 42; };
            lx.utils.crypto.myFlag = true;
            lx.EVENT_NAMES.myEvent = 'myEvent';
            lx.currentScriptInfo.myFlag = 1;
            var hijackBlocked = 0;
            try { lx.request = function () {}; } catch (e) { hijackBlocked++; }
            try {
              Object.defineProperty(lx, 'send', { value: function () {} });
            } catch (e) { hijackBlocked++; }
            try { globalThis.lx = {}; } catch (e) { hijackBlocked++; }
            lx.on('request', () => {
              var ok = lx.myCache.hits === 0 && lx.utils.myHelper() === 42 &&
                lx.utils.crypto.myFlag === true &&
                lx.EVENT_NAMES.myEvent === 'myEvent' &&
                lx.currentScriptInfo.myFlag === 1 && hijackBlocked === 3 &&
                typeof lx.request === 'function' &&
                typeof lx.send === 'function';
              return ok
                ? { url: 'https://cdn.example.com/a.mp3',
                    qmc2_ekey: '', expires_in: '3600' }
                : Promise.reject(new Error('lock-keys shape broken'));
            });
            lx.send('inited', { sources: { wy: {
              name: 'wy', type: 'music',
              actions: ['musicUrl'], qualitys: ['128k'] } } });
        """.trimIndent()
        val sandbox = QuickJsSandbox(script, meta, mockOk())
        try {
            sandbox.initialize()
            val raw = sandbox.dispatchMusicUrl(
                LxProtocol.requestEnvelopeJson(song, "wy", "128k"),
            )
            val parsed = LxProtocol.parseMusicUrlResult(raw)
            assertEquals("https://cdn.example.com/a.mp3", parsed.url)
            assertTrue(!parsed.encrypted)
            assertEquals(null, parsed.encryption)
            assertEquals(3600L, parsed.expiresInSec)
        } finally {
            sandbox.close()
        }
    }
}
