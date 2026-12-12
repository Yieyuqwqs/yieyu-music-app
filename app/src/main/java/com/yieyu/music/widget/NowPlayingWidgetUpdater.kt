package com.yieyu.music.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.widget.RemoteViews
import com.yieyu.core.domain.repository.ArtworkSource
import com.yieyu.core.domain.util.PlaybackIntents
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.NowPlayingLyricStore
import com.yieyu.core.player.artwork.ArtworkCache
import com.yieyu.core.player.service.NotificationActionReceiver
import com.yieyu.music.MainActivity
import com.yieyu.music.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * 桌面小组件的更新器：观察播放状态 + 当前歌词，把 RemoteViews 推给桌面。
 *
 * ## 节流（小组件最容易做成电量杀手的地方）
 * - 进度流约 250ms 一帧，但只有渲染指纹（歌/播放意图/上下首可用性/
 *   当前歌词行文本/封面 URL）变化才真正推 RemoteViews；
 *   一行歌词唱几秒就只推一次，间奏/长行不推。
 * - 歌词行连跳时再加一道最小间隔（[MIN_PUSH_INTERVAL_MS]）：
 *   切歌/播放暂停是用户动作，立即推；纯歌词行变化可以等一等。
 * - updatePeriodMillis=0：不靠系统周期唤醒。进程活着时靠这里的观察，
 *   进程死了小组件停在最后一帧，点控制按钮会冷启动进程
 *   （MusicApp.onCreate 里 start 本类）并恢复观察。
 *
 * ## 为什么用 Provider 懒注入
 * MusicApp 每次冷启动都会碰到本类。没放小组件的用户不该为此
 * 提前创建播放器/歌词仓库（SessionMusicPlayer 一创建就连会话拉服务）。
 * 所以 [start] 先查桌面上有没有小组件，没有就直接返回、什么都不碰。
 *
 * ## 控制走哪条路
 * 播放/暂停/上一首/下一首发显式广播给现有的 [NotificationActionReceiver]
 * （与通知栏按钮同一入口、同一语义，exported=false 外部伪造不了）。
 * 点小组件本体打开播放页：MainActivity + EXTRA_OPEN_PLAYER，
 * 与通知点击同一契约。
 */
@Singleton
class NowPlayingWidgetUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
    private val playerProvider: Provider<MusicPlayer>,
    private val lyricStoreProvider: Provider<NowPlayingLyricStore>,
    private val artworkCache: ArtworkCache,
    private val artworkSourceProvider: Provider<ArtworkSource>,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var artworkJob: Job? = null

    /** 最近一次推给桌面的渲染内容（封面补下载完后靠它重推） */
    private var lastRender: Render? = null
    private var lastPushAtMs = 0L

    /** 单-entry 封面位图缓存：同 URL 不重复解码（切歌才换） */
    private var cachedCoverUrl: String? = null
    private var cachedCover: Bitmap? = null
    private var placeholderCover: Bitmap? = null

    /** 正在补下载的封面 URL，避免同一张图反复起协程 */
    private var ensuringCoverUrl: String? = null

    /** 补下载/解码失败的封面 URL：本曲内不再重试，免得每行歌词都打一遍缓存 */
    private var failedCoverUrl: String? = null

    private data class Render(
        val songKey: String?,
        val title: String,
        val artist: String,
        val lyricLine: String,
        val playing: Boolean,
        val hasPrevious: Boolean,
        val hasNext: Boolean,
        val coverUrl: String?,
    )

    /** 开始观察（幂等）。桌面上没有小组件时什么都不做。 */
    @Synchronized
    fun start() {
        if (observeJob?.isActive == true) return
        if (widgetIds().isEmpty()) return
        val player = playerProvider.get()
        val lyricStore = lyricStoreProvider.get()
        observeJob = scope.launch {
            combine(player.state, lyricStore.snapshot, player.positionMs) { state, lyric, pos ->
                val song = state.currentSong
                val songKey = song?.let { "${it.source.name}|${it.id}" }
                // 歌词快照与当前曲对不上（切歌瞬间旧词还没清）时宁可空着，不串台
                val line = if (song != null && lyric.songKey == songKey) {
                    lyric.lyric.lineAt(pos)?.text
                        ?: lyric.lyric.lines.firstOrNull()?.text
                        ?: ""
                } else {
                    ""
                }
                Render(
                    songKey = songKey,
                    title = song?.title?.takeIf { it.isNotBlank() } ?: "YieYu Music",
                    artist = song?.artist?.takeIf { it.isNotBlank() }
                        ?: if (song == null) "尚未播放" else "",
                    lyricLine = line,
                    // 图标按用户意图（playWhenReady），与通知栏一致：
                    // 缓冲中 isPlaying=false 但意图是播，图标该显示暂停
                    playing = state.playWhenReady,
                    hasPrevious = state.hasPrevious,
                    hasNext = state.hasNext,
                    coverUrl = song?.coverUrl,
                )
            }
                .distinctUntilChanged()
                .collect { render ->
                    val previous = lastRender
                    val urgent = previous == null ||
                        previous.songKey != render.songKey ||
                        previous.playing != render.playing
                    if (!urgent) {
                        val waitMs = MIN_PUSH_INTERVAL_MS -
                            (System.currentTimeMillis() - lastPushAtMs)
                        if (waitMs > 0) delay(waitMs)
                    }
                    push(render)
                }
        }
    }

    /** 最后一个小组件被移除：停观察，别为不存在的桌面白耗电 */
    @Synchronized
    fun stop() {
        observeJob?.cancel()
        observeJob = null
        artworkJob?.cancel()
        artworkJob = null
        lastRender = null
    }

    /**
     * 系统要求刷新（onUpdate/onEnabled/开机恢复）：
     * 确保观察在跑，并把当前状态立刻推一帧（不等下一次指纹变化）。
     */
    fun refreshNow() {
        if (widgetIds().isEmpty()) return
        start()
        val player = playerProvider.get()
        val lyricStore = lyricStoreProvider.get()
        val state = player.state.value
        val song = state.currentSong
        val songKey = song?.let { "${it.source.name}|${it.id}" }
        val lyric = lyricStore.snapshot.value
        val line = if (song != null && lyric.songKey == songKey) {
            lyric.lyric.lineAt(player.positionMs.value)?.text
                ?: lyric.lyric.lines.firstOrNull()?.text
                ?: ""
        } else {
            ""
        }
        push(
            Render(
                songKey = songKey,
                title = song?.title?.takeIf { it.isNotBlank() } ?: "YieYu Music",
                artist = song?.artist?.takeIf { it.isNotBlank() }
                    ?: if (song == null) "尚未播放" else "",
                lyricLine = line,
                playing = state.playWhenReady,
                hasPrevious = state.hasPrevious,
                hasNext = state.hasNext,
                coverUrl = song?.coverUrl,
            ),
        )
    }

    private fun widgetIds(): IntArray = runCatching {
        AppWidgetManager.getInstance(context).getAppWidgetIds(
            ComponentName(context, NowPlayingWidgetProvider::class.java),
        )
    }.getOrDefault(IntArray(0))

    private fun push(render: Render) {
        val ids = widgetIds()
        if (ids.isEmpty()) return
        // 切歌后给失败过的封面一次重试机会（网络可能已经恢复）
        if (lastRender?.songKey != render.songKey) failedCoverUrl = null
        lastRender = render
        lastPushAtMs = System.currentTimeMillis()
        val views = RemoteViews(context.packageName, R.layout.widget_now_playing)
        views.setTextViewText(R.id.widget_title, render.title)
        views.setTextViewText(R.id.widget_artist, render.artist)
        views.setViewVisibility(
            R.id.widget_artist,
            if (render.artist.isEmpty()) View.GONE else View.VISIBLE,
        )
        views.setTextViewText(R.id.widget_lyric, render.lyricLine)
        views.setViewVisibility(
            R.id.widget_lyric,
            if (render.lyricLine.isEmpty()) View.GONE else View.VISIBLE,
        )
        views.setImageViewBitmap(R.id.widget_cover, coverBitmap(render.coverUrl))
        views.setImageViewResource(
            R.id.widget_toggle,
            if (render.playing) {
                android.R.drawable.ic_media_pause
            } else {
                android.R.drawable.ic_media_play
            },
        )
        views.setImageViewResource(R.id.widget_prev, android.R.drawable.ic_media_previous)
        views.setImageViewResource(R.id.widget_next, android.R.drawable.ic_media_next)
        // 上下首不可用就隐藏（与通知栏同一取舍：不画点了没反应的按钮）
        views.setViewVisibility(
            R.id.widget_prev,
            if (render.hasPrevious) View.VISIBLE else View.INVISIBLE,
        )
        views.setViewVisibility(
            R.id.widget_next,
            if (render.hasNext) View.VISIBLE else View.INVISIBLE,
        )
        views.setOnClickPendingIntent(R.id.widget_root, openPlayerIntent())
        views.setOnClickPendingIntent(
            R.id.widget_prev,
            controlIntent(NotificationActionReceiver.ACTION_PREVIOUS, REQUEST_PREVIOUS),
        )
        views.setOnClickPendingIntent(
            R.id.widget_toggle,
            controlIntent(NotificationActionReceiver.ACTION_TOGGLE, REQUEST_TOGGLE),
        )
        views.setOnClickPendingIntent(
            R.id.widget_next,
            controlIntent(NotificationActionReceiver.ACTION_NEXT, REQUEST_NEXT),
        )
        runCatching {
            AppWidgetManager.getInstance(context).updateAppWidget(ids, views)
        }
    }

    /**
     * 封面：先查现有磁盘缓存（播放链路预取过的大概率命中），
     * 解码采样到小组件尺寸并缓存位图；没命中先给占位图，
     * 后台补下载（走 ArtworkCache.ensure 的 single-flight/负缓存），
     * 下完且还是当前曲再重推一帧——不为一张图阻塞推送。
     */
    private fun coverBitmap(url: String?): Bitmap {
        if (url.isNullOrBlank()) return placeholder()
        if (url == cachedCoverUrl) cachedCover?.let { return it }
        if (url == failedCoverUrl) return placeholder()
        val bytes = artworkCache.peek(url)
        if (bytes != null) {
            val bitmap = decodeSampled(bytes)
            if (bitmap != null) {
                cachedCoverUrl = url
                cachedCover = bitmap
                return bitmap
            }
            failedCoverUrl = url
            return placeholder()
        }
        if (ensuringCoverUrl != url) {
            ensuringCoverUrl = url
            artworkJob?.cancel()
            artworkJob = scope.launch {
                // catching 重抛 CancellationException：runCatching 吞取消会让
                // 已停的小组件观察在取消后继续回写 failedCoverUrl 并重推
                val fetched = com.yieyu.music.catching {
                    artworkCache.ensure(url, artworkSourceProvider.get())
                }.getOrNull()
                if (ensuringCoverUrl == url) ensuringCoverUrl = null
                if (fetched == null) failedCoverUrl = url
                val render = lastRender ?: return@launch
                if (fetched != null && render.coverUrl == url) {
                    // 让下一次 coverBitmap 重新解码（缓存里现在有了）
                    cachedCoverUrl = null
                    cachedCover = null
                    push(render)
                }
            }
        }
        return placeholder()
    }

    private fun decodeSampled(bytes: ByteArray): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        // 最长边封顶 COVER_PX*2：RemoteViews 位图经 Binder 送
        // 小组件宿主，此前放行 768px 方图（2.3MB parcel）；
        // 显示位 192px，384 已是 2 倍锐度，足够且事务安全。
        val maxPx = COVER_PX * 2
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return@runCatching null
        val longest = maxOf(decoded.width, decoded.height)
        if (longest <= maxPx) {
            decoded
        } else {
            val scale = maxPx.toFloat() / longest
            Bitmap.createScaledBitmap(
                decoded,
                maxOf(1, (decoded.width * scale).toInt()),
                maxOf(1, (decoded.height * scale).toInt()),
                true,
            ).also { if (it !== decoded) decoded.recycle() }
        }
    }.getOrNull()

    /** 占位封面：与通知栏同风格的深灰底 + 音符点，画一次缓存复用 */
    private fun placeholder(): Bitmap {
        placeholderCover?.let { return it }
        val size = COVER_PX
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A3140.toInt() }
        canvas.drawRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), paint)
        paint.color = 0xFF6E7A91.toInt()
        canvas.drawCircle(size * 0.5f, size * 0.42f, size * 0.13f, paint)
        canvas.drawRect(size * 0.47f, size * 0.42f, size * 0.53f, size * 0.72f, paint)
        placeholderCover = bitmap
        return bitmap
    }

    private fun openPlayerIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(PlaybackIntents.EXTRA_OPEN_PLAYER, true)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
        }
        return PendingIntent.getActivity(
            context,
            REQUEST_OPEN_PLAYER,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun controlIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        /** 纯歌词行变化的最小推送间隔；切歌/播放暂停不受此限 */
        private const val MIN_PUSH_INTERVAL_MS = 350L

        /** 封面解码目标边长（px）：64dp 在高密度屏约 192px，够清晰也不撑爆 RemoteViews */
        private const val COVER_PX = 192

        // 与通知栏按钮的 requestCode（101-103）错开，避免 PendingIntent 互相覆盖
        private const val REQUEST_PREVIOUS = 201
        private const val REQUEST_TOGGLE = 202
        private const val REQUEST_NEXT = 203
        private const val REQUEST_OPEN_PLAYER = 204
    }
}
