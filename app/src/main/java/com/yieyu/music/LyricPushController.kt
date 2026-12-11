package com.yieyu.music

import android.content.Context
import android.os.Build
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.NowPlayingLyricStore
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.proify.lyricon.lyric.model.LyricWord
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.LyriconProvider
import io.github.proify.lyricon.provider.service.addConnectionListener
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 系统歌词推送（Lyricon / 音乐上岛）的唯一控制器：
 * 数据源与播放页、桌面歌词共用 [NowPlayingLyricStore] 一份，不重复拉歌词。
 *
 * - Lyricon（词幕）：走官方 Provider 协议（实现已 vendoring 到
 *   io.github.proify.lyricon 包下，原因见 libs.versions.toml）
 *   向 Lyricon 中央服务推送整首结构化歌词（行/逐字/翻译）+ 进度 + 播放状态。
 *   显示端需要用户装 Lyricon App 并在 LSPosed 里启用模块（作用域系统界面），
 *   本 App 只负责按协议推送；协议要求 Android 8.1+，低版本开关打开也不推送
 *   （设置页如实标注）。没装 Lyricon 时连接不上，推送静默无副作用。
 * - 音乐上岛：把整首 LRC 按 ColorOS 的 lyricInfo JSON 格式写进媒体会话
 *   metadata extras，流体云/锁屏歌词由系统决定是否显示（版本与白名单
 *   不在本机控制内，设置页如实标注）。
 *
 * 两个开关都关时不创建 Provider、不写 extras，零常驻开销。
 */
@Singleton
class LyricPushController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
    private val lyricStore: NowPlayingLyricStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lyriconProvider: LyriconProvider? = null
    private var lyriconConnected = false
    private var started = false

    /** 上次推送的歌曲键+歌词内容哈希，避免同一首歌重复 setSong；
     *  用内容哈希而非行数：歌词校准改了时间也要重推 */
    private var lastPushedKey: String? = null
    private var lastIslandKey: String? = null
    private var lastPositionPushMs = 0L

    fun start() {
        if (started) return
        started = true
        AppPrefs.init(context)
        // 歌/歌词/开关变化 -> 整首推送
        scope.launch {
            combine(
                AppPrefs.state,
                lyricStore.snapshot,
            ) { prefs, snapshot -> prefs to snapshot }
                .collect { (prefs, snapshot) ->
                    syncLyricon(prefs, snapshot.song, snapshot.lyric)
                    syncIsland(prefs, snapshot.song, snapshot.lyric)
                }
        }
        // 进度/播放状态 -> Lyricon（节流到约 2 次/秒，seek 大跳立即推）
        scope.launch {
            combine(
                player.positionMs,
                player.state.map { it.playWhenReady }.distinctUntilChanged(),
            ) { position, playing -> position to playing }
                .collect { (position, playing) ->
                    val provider = lyriconProvider ?: return@collect
                    if (!lyriconConnected) return@collect
                    val now = System.currentTimeMillis()
                    if (now - lastPositionPushMs >= POSITION_PUSH_INTERVAL_MS) {
                        lastPositionPushMs = now
                        runCatching {
                            provider.player.setPosition(position)
                            provider.player.setPlaybackState(playing)
                        }
                    }
                }
        }
    }

    private fun syncLyricon(prefs: AppPrefsState, song: Song?, lyric: Lyric) {
        if (!prefs.lyriconEnabled || Build.VERSION.SDK_INT < LYRICON_MIN_SDK) {
            destroyLyricon()
            return
        }
        val provider = lyriconProvider ?: createLyricon() ?: return
        if (song == null) {
            lastPushedKey = null
            return
        }
        val key = "${song.source.name}|${song.id}|${lyric.hashCode()}"
        if (key == lastPushedKey && lyriconConnected) return
        if (!lyriconConnected) return // 连上后由连接回调补推
        pushSong(provider, song, lyric)
        lastPushedKey = key
    }

    private fun createLyricon(): LyriconProvider? = runCatching {
        LyriconFactory.createProvider(context).also { provider ->
            provider.service.addConnectionListener {
                onConnected {
                    lyriconConnected = true
                    lastPushedKey = null
                    val snapshot = lyricStore.snapshot.value
                    snapshot.song?.let { pushSong(provider, it, snapshot.lyric) }
                }
                onReconnected {
                    lyriconConnected = true
                    lastPushedKey = null
                    val snapshot = lyricStore.snapshot.value
                    snapshot.song?.let { pushSong(provider, it, snapshot.lyric) }
                }
                onDisconnected { lyriconConnected = false }
                onConnectTimeout { lyriconConnected = false }
            }
            provider.register()
            lyriconProvider = provider
        }
    }.getOrNull()

    private fun destroyLyricon() {
        val provider = lyriconProvider ?: return
        lyriconProvider = null
        lyriconConnected = false
        lastPushedKey = null
        runCatching { provider.destroy() }
    }

    private fun pushSong(provider: LyriconProvider, song: Song, lyric: Lyric) {
        runCatching {
            val lines = lyric.lines
            provider.player.setSong(
                io.github.proify.lyricon.lyric.model.Song(
                    id = "${song.source.name}|${song.id}",
                    name = song.title,
                    artist = song.artist,
                    duration = song.durationMs,
                    lyrics = lines.mapIndexed { index, line ->
                        val end = lines.getOrNull(index + 1)?.timeMs
                            ?: maxOf(line.timeMs, song.durationMs)
                        RichLyricLine(
                            begin = line.timeMs,
                            end = end,
                            text = line.text,
                            translation = line.translation,
                            words = line.words.map { word ->
                                LyricWord(
                                    text = word.text,
                                    begin = word.startMs,
                                    end = word.endMs,
                                )
                            }.takeIf { it.isNotEmpty() },
                        )
                    },
                ),
            )
            provider.player.setDisplayTranslation(true)
            provider.player.setPosition(player.positionMs.value)
            provider.player.setPlaybackState(player.state.value.playWhenReady)
        }
    }

    private fun syncIsland(prefs: AppPrefsState, song: Song?, lyric: Lyric) {
        if (!prefs.islandLyricEnabled || song == null || lyric.lines.isEmpty()) {
            if (lastIslandKey != null) {
                lastIslandKey = null
                player.setIslandLyric(null, null)
            }
            return
        }
        val key = "${song.source.name}|${song.id}|${lyric.hashCode()}"
        if (key == lastIslandKey) return
        lastIslandKey = key
        player.setIslandLyric(islandJson(song, lyric), "${song.source.name}|${song.id}")
    }

    /** ColorOS lyricInfo JSON：songName/artist/lyric(整首LRC)/songId 等字段 */
    private fun islandJson(song: Song, lyric: Lyric): String {
        val lrc = buildString {
            lyric.lines.forEach { line ->
                val totalSec = line.timeMs / 1000
                append(
                    "[%02d:%02d.%02d]%s\n".format(
                        totalSec / 60,
                        totalSec % 60,
                        (line.timeMs % 1000) / 10,
                        line.text,
                    ),
                )
            }
        }
        return JSONObject()
            .put("songName", song.title)
            .put("artist", song.artist)
            .put("albumName", song.album ?: "")
            .put("songId", song.id)
            .put("duration", song.durationMs)
            .put("lyric", lrc)
            .toString()
    }

    private companion object {
        /** Lyricon Provider SDK 要求 Android 8.1（API 27）+ */
        const val LYRICON_MIN_SDK = 27
        const val POSITION_PUSH_INTERVAL_MS = 500L
    }
}
