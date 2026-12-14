package com.yieyu.core.player

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import com.yieyu.core.domain.repository.CarLyricMode

/**
 * 蓝牙 / 车载歌词的 metadata 写入点：包住真正的 ExoPlayer 只改一件事——
 * [getMediaMetadata] 按策略把当前歌词行借栏写进会话 metadata。
 *
 * 为什么不改 MediaItem：替换当前曲的 MediaItem（哪怕只改 metadata）会让
 * ExoPlayer 重建播放源重新缓冲，每句歌词卡一下。ForwardingPlayer 这一层
 * 只影响 MediaSession 对外报的 metadata（蓝牙 AVRCP / 车机 / 锁屏 / 手表），
 * 播放源、队列、通知栏（读 MediaItem 原始 metadata）全都不动。
 *
 * 节流：歌词行变化最快也 [MIN_NOTIFY_INTERVAL_MS] 才通知一次 listeners，
 * 窗口内的变化只保留最新一行、到点补发——快歌逐句刷 metadata 会把蓝牙
 * AVRCP 链路刷爆，部分车机还会因此卡顿/断连。模式切换与清空立即通知。
 *
 * 如实说明：写进 metadata 不等于车机一定显示。对方是否刷新、显示哪一栏
 * 取决于车机/耳机的 AVRCP 版本与固件，App 这边只能保证按策略写、且不刷爆。
 *
 * Seek 门控：会话是外部遥控（车机/手表/系统面板/耳机）的入口，
 * [seekTo] 与 [getCurrentPosition] 覆写转交引擎的防回跳门——不覆写
 * 的话外部 seek 直达 ExoPlayer 绕过门控，车机上同样先回跳再落地，
 * 且与 App 内进度流各说各话。切曲 seek（下标变化）不属于曲内 seek，
 * 照常转发，门靠 owner 变化交还。
 *
 * 线程：所有入口都在主线程（播放器线程亲和性），内部不做同步。
 */
internal class CarLyricMetadataPlayer(
    player: Player,
    /** 曲内 seek 转交引擎（钳位/包络/落盘/防回跳登记都在引擎一处） */
    private val onSeekRequest: (Long) -> Unit,
    /** 采样位置过引擎防回跳门呈现（owner = 当前 mediaId） */
    private val presentedPositionMs: (String?, Long) -> Long,
) : ForwardingPlayer(player) {

    override fun seekTo(positionMs: Long) {
        onSeekRequest(positionMs)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        // 同曲 seek 走引擎门控；切曲 seek 转发原播放器，transition
        // 同步状态、门靠 owner 变化交还，不在这里复制切歌逻辑
        if (mediaItemIndex == currentMediaItemIndex) {
            onSeekRequest(positionMs)
        } else {
            super.seekTo(mediaItemIndex, positionMs)
        }
    }

    override fun getCurrentPosition(): Long =
        presentedPositionMs(currentMediaItem?.mediaId, super.getCurrentPosition())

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
        if (listener !in listeners) listeners += listener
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
        val island = islandLyricJson
        if (island != null && mediaId != null && islandSongKey != null &&
            mediaId.endsWith("|$islandSongKey")
        ) {
            val extras = Bundle(result.extras ?: Bundle()).apply {
                putString(KEY_LYRIC_INFO, island)
            }
            result = result.buildUpon().setExtras(extras).build()
        }
        val line = lyricLine?.takeIf { it.isNotBlank() } ?: return result
        if (mode == CarLyricMode.OFF) return result
        // 切歌后旧歌词行还没被推送方清掉时，靠歌曲键挡住串台：
        // mediaId 形如 "index|source|id"，歌曲键是后两段。
        if (mediaId == null) return result
        val key = lyricSongKey ?: return result
        if (!mediaId.endsWith("|$key")) return result
        return applyCarLyric(result, mode, line)
    }

    /** 音乐上岛歌词推送（整首 lyricInfo JSON）；变化立即通知会话 */
    fun setIslandLyric(json: String?, songKey: String?) {
        // 整首 LRC 进 metadata extras 后，每次会话广播都经 Binder
        // 整份重发（歌词行通知约 1.1 次/秒）。超大 JSON（逐字歌词
        // 可达数百 KB）叠上封面字节会贴 1MB 事务上限，宁可不上岛
        // 也不让 controller 反复断开；不截断，截断的 JSON 是坏数据。
        val clean = json?.takeIf { it.isNotBlank() && it.length <= MAX_ISLAND_LYRIC_CHARS }
        if (clean == islandLyricJson && songKey == islandSongKey) return
        islandLyricJson = clean
        islandSongKey = songKey
        // 上岛歌词是整首一份、切歌才变，不走车载歌词的节流
        lastNotified = null
        notifyMetadataChanged(force = true)
    }

    /** 策略切换：立即生效并通知（用户刚点完开关，车机上要立刻有反应） */
    fun setMode(newMode: CarLyricMode) {
        if (mode == newMode) return
        mode = newMode
        notifyMetadataChanged(force = true)
    }

    /**
     * 当前歌词行推送（NowPlayingLyricStore 按进度算好后调用）。
     * [songKey] 为这行所属歌曲的 source|id；line 为 null 表示当前无行。
     */
    fun setLyricLine(line: String?, songKey: String?) {
        val clean = line?.trim()?.takeIf { it.isNotEmpty() }
        if (clean == lyricLine && songKey == lyricSongKey) return
        lyricLine = clean
        lyricSongKey = songKey
        if (mode == CarLyricMode.OFF) return
        // 清空（切歌/前奏）立即通知，别让上一句在车机上多挂一秒
        notifyMetadataChanged(force = clean == null)
    }

    private fun notifyMetadataChanged(force: Boolean) {
        val snapshot = Triple(mode, lyricLine, lyricSongKey)
        if (snapshot == lastNotified) return
        val now = SystemClock.elapsedRealtime()
        val waitMs = MIN_NOTIFY_INTERVAL_MS - (now - lastNotifyAtMs)
        if (!force && waitMs > 0L) {
            // 窗口内只保留最新一行：旧的待发任务作废，到点发当前值
            pendingNotify?.let { handler.removeCallbacks(it) }
            val task = Runnable {
                pendingNotify = null
                notifyMetadataChanged(force = true)
            }
            pendingNotify = task
            handler.postDelayed(task, waitMs)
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

        /**
         * 按策略借栏（纯函数，可单测）：
         * - TITLE：标题=歌词行，艺人=歌名，专辑=原艺人；
         * - SUBTITLE：标题=歌名，艺人=歌词行，专辑=原艺人；
         * - OFF / 空行：原样返回。
         * displayTitle/subtitle 同步写：不同车机读的栏位不完全一致，
         * 两处都写才能覆盖只认 displayTitle 的固件。
         */
        internal fun applyCarLyric(
            base: MediaMetadata,
            mode: CarLyricMode,
            line: String,
        ): MediaMetadata {
            val clean = line.trim()
            if (mode == CarLyricMode.OFF || clean.isEmpty()) return base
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
