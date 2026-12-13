package com.yieyu.core.player.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player as Media3Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yieyu.core.player.audio.HeaderAwareDataSources
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 弱网切歌容错仪器测试（云端模拟器随 core:player 一起跑）。
 *
 * 本机假 HTTP 服务器三条路：/slow 慢滴（弱网缓冲）、/broken 中途
 * 断流（加载错误）、/good 正常字节。播放器走生产同款拉流工厂
 * [HeaderAwareDataSources.create]（旧版 DefaultHttpDataSource 口径），
 * 只喂数据、不改解析/拉流冻结层。断言的是容错契约：弱网只缓冲
 * 不假死、切到好歌能就绪、断流报错后切歌能恢复、连环快切不崩
 * 不串歌。模拟器 -noaudio 断言就绪/缓冲推进，不断言出声。
 */
@RunWith(AndroidJUnit4::class)
class WeakNetworkSkipE2eTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var context: Context
    private lateinit var server: FakeAudioServer
    private lateinit var player: ExoPlayer
    private val errors = CopyOnWriteArrayList<Int>()

    private data class Snapshot(
        val state: Int,
        val bufferedMs: Long,
        val uri: String?,
    )

    @Before
    fun setUp() {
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
            player.addListener(object : Media3Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    errors += error.errorCode
                }
            })
        }
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync { player.release() }
        server.close()
    }

    private fun play(path: String) {
        instrumentation.runOnMainSync {
            player.setMediaItem(MediaItem.fromUri(server.url(path)))
            player.prepare()
            player.play()
        }
    }

    private fun snapshot(): Snapshot {
        lateinit var snap: Snapshot
        instrumentation.runOnMainSync {
            snap = Snapshot(
                state = player.playbackState,
                bufferedMs = player.bufferedPosition,
                uri = player.currentMediaItem?.localConfiguration?.uri?.toString(),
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

    @Test
    fun slowNetwork_buffersThenSkipToGoodSong_becomesReady() {
        play("/slow.wav")
        // 弱网：进入缓冲而不是假死/报错，切歌前不该就绪
        await("弱网缓冲", TIMEOUT_MS) { it.state == Media3Player.STATE_BUFFERING }

        play("/good.wav")
        await("切好歌就绪", TIMEOUT_MS) {
            it.state == Media3Player.STATE_READY && it.bufferedMs > 0L &&
                it.uri?.endsWith("/good.wav") == true
        }
    }

    @Test
    fun brokenStream_errorsThenSkipToGoodSong_recovers() {
        play("/broken.wav")
        // 中途断流：加载重试耗尽后诚实报错，不无限转圈
        await("断流报错", ERROR_TIMEOUT_MS) { errors.isNotEmpty() }

        play("/good.wav")
        await("报错后切歌恢复", TIMEOUT_MS) {
            it.state == Media3Player.STATE_READY && it.uri?.endsWith("/good.wav") == true
        }
    }

    @Test
    fun rapidSkips_endOnLastSongWithoutStaleState() {
        listOf("/slow.wav", "/good.wav", "/slow.wav", "/good.wav").forEach { path ->
            play(path)
            Thread.sleep(RAPID_SKIP_MS)
        }
        await("连环快切落点", TIMEOUT_MS) {
            it.state == Media3Player.STATE_READY && it.uri?.endsWith("/good.wav") == true
        }
        assertEquals(server.url("/good.wav"), snapshot().uri)
    }

    /** 假音频服务器：同端口按路径分慢滴 / 断流 / 正常三档 */
    private class FakeAudioServer(private val wav: ByteArray) {
        private val socket = ServerSocket(0)
        @Volatile private var running = true

        fun url(path: String): String = "http://127.0.0.1:${socket.localPort}$path"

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
                val rangeStart = RANGE_REGEX.find(headers)?.groupValues?.get(1)?.toInt() ?: 0
                val out = conn.getOutputStream()
                when (path) {
                    "/slow.wav" -> {
                        out.write(headers(wav.size, rangeStart))
                        out.write(wav, rangeStart, SLOW_FIRST_CHUNK)
                        out.flush()
                        Thread.sleep(SLOW_DRIP_MS)
                    }
                    "/broken.wav" -> {
                        out.write(headers(wav.size, rangeStart))
                        out.write(wav, rangeStart, BROKEN_CHUNK)
                        out.flush()
                    }
                    else -> {
                        out.write(headers(wav.size, rangeStart))
                        out.write(wav, rangeStart, wav.size - rangeStart)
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

        private companion object {
            val RANGE_REGEX = Regex("(?i)range:\\s*bytes=(\\d+)-")
            const val SLOW_FIRST_CHUNK = 8_192
            const val BROKEN_CHUNK = 4_096
            const val SLOW_DRIP_MS = 20_000L
        }
    }

    private companion object {
        const val POLL_MS = 100L
        const val TIMEOUT_MS = 15_000L
        const val ERROR_TIMEOUT_MS = 30_000L
        const val RAPID_SKIP_MS = 300L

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
