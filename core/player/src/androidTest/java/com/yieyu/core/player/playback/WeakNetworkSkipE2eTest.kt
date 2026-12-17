package com.yieyu.core.player.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player as Media3Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.TextScan
import com.yieyu.core.nativebridge.NativeSecurity
import com.yieyu.core.player.audio.HeaderAwareDataSources
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** 弱网切歌容错仪器测试（云端模拟器随 core:player 一起跑）。本机假 HTTP 服务器三条路：
 * /slow 慢滴（弱网缓冲）、/broken 中途断流（加载错误）、/good 正常字节。 */
@RunWith(AndroidJUnit4::class)
class WeakNetworkSkipE2eTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var context: Context
    // 可空而非 lateinit：setUp 中途失败时 tearDown 不许再抛 lateinit 把真根因盖掉
    private var server: FakeAudioServer? = null
    private var player: ExoPlayer? = null
    private val errors = CopyOnWriteArrayList<Int>()

    private data class Snapshot(
        val state: Int,
        val bufferedMs: Long,
        val uri: String?,
    )

    @Before
    fun setUp() {
        // 拉流默认 UA 是敏感串、要 native 解密；仪器测试没有 MusicApp 注入解密入口，
        // 不注入则 HeaderAwareDataSources 首次拉流就抛「解密入口未注入」（688/689 三条红根因）
        SensitiveStrings.decryptProvider = { NativeSecurity.unseal(it) }
        context = instrumentation.targetContext
        server = FakeAudioServer(wavBytes()).also { it.start() }
        instrumentation.runOnMainSync {
            player = ExoPlayer.Builder(context)
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(
                        // 具名传参：create 的尾随 lambda 会绑到末参 backupUrlFor，
                        // headersFor 是第二参，必须具名（生产三处同口径）
                        HeaderAwareDataSources.create(
                            context = context,
                            headersFor = { emptyMap() },
                        ),
                    ),
                )
                .build()
            player?.addListener(object : Media3Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    errors += error.errorCode
                }
            })
        }
    }

    @After
    fun tearDown() {
        player?.let { built -> instrumentation.runOnMainSync { built.release() } }
        server?.close()
    }

    private fun fakeServer(): FakeAudioServer =
        requireNotNull(server) { "setUp 没建好假服务器" }

    private fun play(path: String) {
        val built = requireNotNull(player) { "setUp 没建好 player" }
        val fake = requireNotNull(server) { "setUp 没建好假服务器" }
        instrumentation.runOnMainSync {
            built.setMediaItem(MediaItem.fromUri(fake.url(path)))
            built.prepare()
            built.play()
        }
    }

    private fun snapshot(): Snapshot {
        val built = requireNotNull(player) { "setUp 没建好 player" }
        lateinit var snap: Snapshot
        instrumentation.runOnMainSync {
            snap = Snapshot(
                state = built.playbackState,
                bufferedMs = built.bufferedPosition,
                uri = built.currentMediaItem?.localConfiguration?.uri?.toString(),
            )
        }
        return snap
    }

    private fun await(label: String, timeoutMs: Long, predicate: (Snapshot) -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var snap = snapshot()
        while (System.currentTimeMillis() < deadline && !predicate(snap)) {
            Thread.sleep(POLL_MS)
            snap = snapshot()
        }
        assertTrue("$label 超时，最后状态 $snap 错误 $errors", predicate(snap))
    }

    /** 等假服务器真收到某路径的第 [atLeast] 个请求（状态等待，不靠 sleep 猜） */
    private fun awaitHit(path: String, atLeast: Int) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && fakeServer().hits(path) < atLeast) {
            Thread.sleep(POLL_MS)
        }
        assertTrue(
            "假服务器没收到 $path 第 $atLeast 个请求，实际 ${fakeServer().hits(path)}，错误 $errors",
            fakeServer().hits(path) >= atLeast,
        )
    }

    @Test
    fun slowNetwork_buffersThenSkipToGoodSong_becomesReady() {
        play("/slow.wav")
        // 弱网：请求真到了服务器、首块已喂但慢滴不完——停在缓冲、不报错、
        // 不假装就绪（只看 BUFFERING 在 prepare 后立刻成立，证明不了真连上，所以带上服务器命中计数）
        awaitHit("/slow.wav", atLeast = 1)
        await("弱网缓冲", TIMEOUT_MS) {
            it.state == Media3Player.STATE_BUFFERING &&
                it.uri?.endsWith("/slow.wav") == true
        }
        assertTrue("弱网缓冲期不该报错，实际 $errors", errors.isEmpty())

        play("/good.wav")
        await("切好歌就绪", TIMEOUT_MS) {
            it.state == Media3Player.STATE_READY && it.bufferedMs > 0L &&
                it.uri?.endsWith("/good.wav") == true
        }
        assertTrue("切好歌后不该报错，实际 $errors", errors.isEmpty())
    }

    @Test
    fun brokenStream_errorsThenSkipToGoodSong_recovers() {
        play("/broken.wav")
        // 中途断流 + 续传 416：不可重试，诚实报错，不无限转圈
        await("断流报错", ERROR_TIMEOUT_MS) { errors.isNotEmpty() }
        assertTrue(
            "断流应走过续传重试，/broken 命中 ${fakeServer().hits("/broken.wav")}",
            fakeServer().hits("/broken.wav") >= 2,
        )
        val errorCount = errors.size

        play("/good.wav")
        await("报错后切歌恢复", TIMEOUT_MS) {
            it.state == Media3Player.STATE_READY && it.uri?.endsWith("/good.wav") == true
        }
        assertEquals("恢复后不该新增错误", errorCount, errors.size)
    }

    @Test
    fun rapidSkips_endOnLastSongWithoutStaleState() {
        // 每切一首等服务器真收到请求再切下一首：快切压力在，
        // 时序由命中计数钉住，不靠固定 sleep 猜加载进度
        listOf("/slow.wav", "/good.wav", "/slow.wav", "/good.wav").forEach { path ->
            val baseline = fakeServer().hits(path)
            play(path)
            awaitHit(path, atLeast = baseline + 1)
        }
        await("连环快切落点", TIMEOUT_MS) {
            it.state == Media3Player.STATE_READY && it.uri?.endsWith("/good.wav") == true
        }
        assertEquals(fakeServer().url("/good.wav"), snapshot().uri)
        assertTrue("连环快切不该报错，实际 $errors", errors.isEmpty())
    }

    /** 假音频服务器：同端口按路径分慢滴 / 断流 / 正常三档 */
    private class FakeAudioServer(private val wav: ByteArray) {
        private val socket = ServerSocket(0)
        @Volatile private var running = true
        private val hitCounters = ConcurrentHashMap<String, AtomicInteger>()

        fun url(path: String): String = "http://127.0.0.1:${socket.localPort}$path"

        /** 某路径已收到的请求数（测试等状态用，不靠 sleep 猜） */
        fun hits(path: String): Int = hitCounters[path]?.get() ?: 0

        fun start() {
            thread(isDaemon = true, name = "fake-audio-server") {
                while (running) {
                    runCatching { socket.accept() }
                        .onSuccess { client ->
                            thread(isDaemon = true) { runCatching { serve(client) } }
                        }
                        .onFailure { running = false }
                }
            }
        }

        fun close() {
            running = false
            runCatching { socket.close() }
        }

        private fun serve(client: Socket) {
            client.use { conn ->
                val reader = BufferedReader(InputStreamReader(conn.getInputStream()))
                val requestLine = reader.readLine().orEmpty()
                val headers = generateSequence { reader.readLine() }
                    .takeWhile { it.isNotEmpty() }
                    .joinToString("\n")
                val path = requestLine.split(" ").getOrNull(1).orEmpty()
                hitCounters.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
                // 续传偏移钳进文件范围：分块写一律按剩余字节钳制，
                // 近 EOF 时 write(off+len>size) 会抛错把响应写坏
                val rangeStart = (rangeStartOf(headers) ?: 0)
                    .coerceIn(0, wav.size)
                val remaining = wav.size - rangeStart
                val out = conn.getOutputStream()
                when {
                    // 断流后的续传请求：文件尾巴已经没了，416 判死。默认重试策略把 416 当 position-out-of
                    // -range 不可重试，报错路径确定，不靠提取器分块时序
                    path == "/broken.wav" && rangeStart >= BROKEN_CHUNK -> {
                        out.write(rangeNotSatisfiable(wav.size))
                        out.flush()
                    }
                    path == "/slow.wav" -> {
                        out.write(headers(wav.size, rangeStart))
                        out.write(wav, rangeStart, minOf(SLOW_FIRST_CHUNK, remaining))
                        out.flush()
                        Thread.sleep(SLOW_DRIP_MS)
                    }
                    path == "/broken.wav" -> {
                        out.write(headers(wav.size, rangeStart))
                        out.write(wav, rangeStart, minOf(BROKEN_CHUNK, remaining))
                        out.flush()
                    }
                    else -> {
                        out.write(headers(wav.size, rangeStart))
                        out.write(wav, rangeStart, remaining)
                        out.flush()
                    }
                }
            }
        }

        private fun headers(total: Int, rangeStart: Int): ByteArray {
            val length = total - rangeStart
            val status = if (rangeStart > 0) {
                "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Range: bytes $rangeStart-${total - 1}/$total\r\n"
            } else {
                "HTTP/1.1 200 OK\r\n"
            }
            return (status +
                "Content-Type: audio/wav\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Content-Length: $length\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
        }

        private fun rangeNotSatisfiable(total: Int): ByteArray =
            ("HTTP/1.1 416 Range Not Satisfiable\r\n" +
                "Content-Range: bytes */$total\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)

        /** Range: bytes=N- 的 N（大小写不敏感），无则 null */
        private fun rangeStartOf(headers: String): Int? {
            var from = 0
            while (true) {
                val at = TextScan.indexOfIgnoreCase(headers, "range:", from)
                if (at < 0) return null
                val afterColon = TextScan.skipSpaces(headers, at + "range:".length)
                if (TextScan.startsWithIgnoreCase(headers, afterColon, "bytes=")) {
                    val start = afterColon + "bytes=".length
                    val end = TextScan.runEnd(headers, start, TextScan::isDigit)
                    if (end > start && end < headers.length && headers[end] == '-') {
                        return headers.substring(start, end).toInt()
                    }
                }
                from = at + 1
            }
        }

        private companion object {
            const val SLOW_FIRST_CHUNK = 8_192
            const val BROKEN_CHUNK = 4_096
            const val SLOW_DRIP_MS = 20_000L
        }
    }

    private companion object {
        const val POLL_MS = 100L
        const val TIMEOUT_MS = 15_000L
        const val ERROR_TIMEOUT_MS = 30_000L

        /** 5 秒 22050Hz 单声道静音 WAV：真字节、真容器，提取器认得 */
        fun wavBytes(): ByteArray {
            val sampleRate = 22_050
            val dataSize = sampleRate * 5 * 2
            val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
            buffer.putInt(36 + dataSize)
            buffer.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            buffer.putInt(16)
            buffer.putShort(1)
            buffer.putShort(1)
            buffer.putInt(sampleRate)
            buffer.putInt(sampleRate * 2)
            buffer.putShort(2)
            buffer.putShort(16)
            buffer.put("data".toByteArray(Charsets.US_ASCII))
            buffer.putInt(dataSize)
            return buffer.array()
        }
    }
}
