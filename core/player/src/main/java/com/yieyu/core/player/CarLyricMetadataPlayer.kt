package com.yieyu.core.player

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import com.yieyu.core.domain.repository.CarLyricMode

/** 蓝牙 / 车载歌词的 metadata 写入点：包住真正的 ExoPlayer 只改一件事——[
 * getMediaMetadata] 按策略把当前歌词行借栏写进会话 metadata。 */
internal class CarLyricMetadataPlayer(player: Player) : ForwardingPlayer(player) {

    private val listeners = mutableListOf<Player.Listener>()
    private val handler = Handler(Looper.getMainLooper())

    private var mode: CarLyricMode = CarLyricMode.OFF
    private var lyricLine: String? = null

    /** 歌词行所属歌曲键（source|id）；与当前曲对不上就当没有，防切歌瞬间串台 */
    private var lyricSongKey: String? = null

    /** 音乐上岛 lyricInfo JSON（整首 LRC）；null = 未开启/无歌词 */
    private var islandLyricJson: String? = null
    private var islandSongKey: String? = null

    private var lastNotifyAtMs: Long = 0L
    private var pendingNotify: Runnable? = null

    /** 上次真正通知出去的 (模式, 歌词行, 歌曲键)，去重用 */
    private var lastNotified: Triple<CarLyricMode, String?, String?>? = null

    override fun addListener(listener: Player.Listener) {
        listener.takeUnless { it in listeners }?.let { listeners += it }
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        listeners -= listener
        super.removeListener(listener)
    }

    override fun getMediaMetadata(): MediaMetadata {
        var result = super.getMediaMetadata()
        val mediaId = currentMediaItem?.mediaId
        // 音乐上岛：lyricInfo extras（ColorOS 流体云/锁屏歌词读这个键；
        // 是否上岛取决于系统版本与白名单，本机只保证按协议写进去）
        islandSongKey?.let { islandKey ->
            islandLyricJson?.let { island ->
                mediaId?.takeIf { it.endsWith("|$islandKey") }?.let {
                    val extras = Bundle(result.extras ?: Bundle()).apply {
                        putString(KEY_LYRIC_INFO, island)
                    }
                    result = result.buildUpon().setExtras(extras).build()
                }
            }
        }
        val line = lyricLine?.takeIf { it.isNotBlank() } ?: return result
        // 切歌后旧歌词行还没被推送方清掉时，靠歌曲键挡住串台：
        // mediaId 形如 "index|source|id"，歌曲键是后两段。
        val key = lyricSongKey?.takeIf { mode != CarLyricMode.OFF }
            ?: return result
        mediaId?.takeIf { it.endsWith("|$key") } ?: return result
        return applyCarLyric(result, mode, line)
    }

    /** 音乐上岛歌词推送（整首 lyricInfo JSON）；变化立即通知会话 */
    fun setIslandLyric(json: String?, songKey: String?) {
        // 整首 LRC 进 metadata extras 后，每次会话广播都经 Binder 整份重发（歌词行通知约
        // 1.1 次/秒）。
        val clean = json?.takeIf { it.isNotBlank() && it.length <= MAX_ISLAND_LYRIC_CHARS }
        listOf(clean, songKey)
            .takeUnless { clean == islandLyricJson && songKey == islandSongKey }
            ?.let {
                islandLyricJson = clean
                islandSongKey = songKey
                // 上岛歌词是整首一份、切歌才变，不走车载歌词的节流
                lastNotified = null
                notifyMetadataChanged(force = true)
            }
    }

    /** 策略切换：立即生效并通知（用户刚点完开关，车机上要立刻有反应） */
    fun setMode(newMode: CarLyricMode) {
        newMode.takeUnless { it == mode }?.let {
            mode = it
            notifyMetadataChanged(force = true)
        }
    }

    /** 当前歌词行推送（NowPlayingLyricStore 按进度算好后调用）。[songKey] 为这行所属
     * 歌曲的 source|id；line 为 null 表示当前无行。 */
    fun setLyricLine(line: String?, songKey: String?) {
        val clean = line?.trim()?.takeIf { it.isNotEmpty() }
        listOf(clean, songKey)
            .takeUnless { clean == lyricLine && songKey == lyricSongKey }
            ?.let {
                lyricLine = clean
                lyricSongKey = songKey
                mode.takeUnless { mode == CarLyricMode.OFF }?.let {
                    // 清空（切歌/前奏）立即通知，别让上一句在车机上多挂一秒
                    notifyMetadataChanged(force = clean == null)
                }
            }
    }

    private fun notifyMetadataChanged(force: Boolean) {
        val snapshot = Triple(mode, lyricLine, lyricSongKey)
        snapshot.takeUnless { it == lastNotified } ?: return
        val now = SystemClock.elapsedRealtime()
        val waitMs = MIN_NOTIFY_INTERVAL_MS - (now - lastNotifyAtMs)
        waitMs.takeIf { !force && it > 0L }?.let { wait ->
            // 窗口内只保留最新一行：旧的待发任务作废，到点发当前值
            pendingNotify?.let { handler.removeCallbacks(it) }
            val task = Runnable {
                pendingNotify = null
                notifyMetadataChanged(force = true)
            }
            pendingNotify = task
            handler.postDelayed(task, wait)
            return
        }
        pendingNotify?.let { handler.removeCallbacks(it) }
        pendingNotify = null
        lastNotifyAtMs = now
        lastNotified = snapshot
        val metadata = mediaMetadata
        // 拷贝一份再遍历：listener 回调里可能增删 listener
        listeners.toList().forEach { it.onMediaMetadataChanged(metadata) }
    }

    companion object {
        /** ColorOS 等系统读整首歌词的 metadata extras 键 */
        const val KEY_LYRIC_INFO = "lyricInfo"

        /** metadata 通知最小间隔：歌词行再密也最多约 1.1 次/秒，不刷爆蓝牙 */
        const val MIN_NOTIFY_INTERVAL_MS = 900L

        /** 上岛 JSON 上限：整首 LRC 正常远小于此，超限不上岛保 Binder */
        const val MAX_ISLAND_LYRIC_CHARS = 128 * 1024

        /** 按策略借栏（纯函数，可单测）：TITLE：标题=歌词行，艺人=歌名，专辑=原艺人；SUBTITLE：标题=歌名，艺人=歌词行，
         * 专辑=原艺人；OFF / 空行：原样返回。 */
        internal fun applyCarLyric(
            base: MediaMetadata,
            mode: CarLyricMode,
            line: String,
        ): MediaMetadata {
            val clean = line.trim()
                .takeIf { mode != CarLyricMode.OFF && it.isNotEmpty() }
                ?: return base
            val songTitle = base.title?.toString()?.takeIf { it.isNotBlank() }
            val artist = base.artist?.toString()?.takeIf { it.isNotBlank() }
            val builder = base.buildUpon()
            when (mode) {
                CarLyricMode.TITLE -> {
                    builder.setTitle(clean).setDisplayTitle(clean)
                    builder.setArtist(songTitle).setSubtitle(songTitle)
                    builder.setAlbumTitle(artist ?: base.albumTitle)
                }
                CarLyricMode.SUBTITLE -> {
                    builder.setArtist(clean).setSubtitle(clean)
                    builder.setAlbumTitle(artist ?: base.albumTitle)
                }
                CarLyricMode.OFF -> Unit
            }
            return builder.build()
        }
    }
}
