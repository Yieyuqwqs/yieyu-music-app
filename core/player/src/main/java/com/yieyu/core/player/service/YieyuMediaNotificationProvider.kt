package com.yieyu.core.player.service

import com.yieyu.core.domain.util.asBit

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import com.google.common.collect.ImmutableList
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.ArtworkSource
import com.yieyu.core.player.R
import com.yieyu.core.player.artwork.ArtworkCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 前台媒体通知：纯系统 MediaStyle，不自绘 RemoteViews。 */
class YieyuMediaNotificationProvider(
    private val context: Context,
    private val artworkCache: ArtworkCache,
    private val artworkSource: ArtworkSource,
    /** 需要重发通知时回调服务走 media3 的受保护入口（PlaybackService.
     * updateNotificationSafely）。 */
    private val requestNotificationUpdate: () -> Unit = {},
) : MediaNotification.Provider {

    private val throttle = NotificationThrottle()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var cached: Notification? = null

    /** 最近一次 createNotification 的入参：异步封面到达后靠它重建并回调 */
    private var lastRequest: Request? = null

    /** 单条目封面缓存：key 是 artworkData 哈希或 artworkUri，换歌即失效 */
    private var artworkEntry: Pair<String, Artwork>? = null
    private var artworkLoad: Job? = null
    private var artworkLoadUrl: String? = null

    /** 最近失败的封面 key：createNotification 频繁调用，坏图不反复下载/解码 */
    private var artworkFailedKey: String? = null

    private data class Request(
        val session: MediaSession,
        val customLayout: ImmutableList<CommandButton>,
        val actionFactory: MediaNotification.ActionFactory,
        val callback: MediaNotification.Provider.Callback,
    )

    private data class Artwork(val bitmap: Bitmap, val accentColor: Int?)

    init {
        createChannel()
    }

    override fun createNotification(
        mediaSession: MediaSession,
        customLayout: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        lastRequest = Request(mediaSession, customLayout, actionFactory, onNotificationChangedCallback)
        val player = mediaSession.player
        val metadata = player.currentMediaItem?.mediaMetadata
        val key = NotificationThrottle.Key(
            songId = player.currentMediaItem?.mediaId,
            isPlaying = player.isPlaying,
            playWhenReady = player.playWhenReady,
            title = metadata?.title?.toString(),
            artist = metadata?.artist?.toString(),
            album = metadata?.albumTitle?.toString(),
            artworkHash = artworkKeyOf(metadata)?.hashCode() ?: 0,
        )
        val notification = when {
            cached != null && !throttle.needsRender(key) -> cached!!
            else -> safeBuild(mediaSession, actionFactory)?.also {
                // 构建成功才提交指纹；失败走 fallback 时下次同语义还会重试，
                // 不会永久停留在降级通知
                throttle.commit(key)
                cached = it
            } ?: fallback(mediaSession, actionFactory)
        }
        loadArtworkIfMissing(player, metadata)
        return MediaNotification(NOTIFICATION_ID, notification)
    }

    override fun getNotificationChannelInfo(): MediaNotification.Provider.NotificationChannelInfo =
        MediaNotification.Provider.NotificationChannelInfo(CHANNEL_ID, "播放控制")

    override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle): Boolean = false

    /** media3 是否已经向我们要过通知：没发过就不凭空造一条出来 */
    val hasPostedNotification: Boolean
        get() = lastRequest != null

    /** 事件驱动的幂等重发（亮屏/解锁/再次点播时由 PlaybackService 调用）：
     * 国产 ROM 会在息屏期间把低优先级媒体通知从锁屏/状态栏清掉。 */
    fun refresh(): Boolean {
        lastRequest ?: return false
        requestNotificationUpdate()
        return true
    }

    /** 前台化被系统拒绝时的降级：同一条 MediaStyle 通知按普通通知发出，锁屏/通知栏播控还在，
     * 只是不占前台服务。 */
    fun postPlainNotification() {
        val request = lastRequest ?: return
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            manager.notify(
                NOTIFICATION_ID,
                createNotification(
                    request.session,
                    request.customLayout,
                    request.actionFactory,
                    request.callback,
                ).notification,
            )
        }
    }

    /** 手动 startForegroundService 的占位通知（与正式通知同 ID）：
     * 服务在 onStartCommand 同步 startForeground 兑现 5 秒契约。 */
    fun foregroundPlaceholder(
        title: String?,
        artist: String?,
        contentIntent: PendingIntent?,
    ): Notification {
        val content = NotificationPaint.content(title, artist, null)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_music_note)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .apply { contentIntent?.let { setContentIntent(it) } }
            .build()
    }

    /** 队列已清空时摘掉通知（含占位）：停播后不留幽灵播控 */
    fun cancelNotification() {
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager)?.cancel(NOTIFICATION_ID)
        }
        cached = null
        throttle.invalidate()
    }

    /** 服务销毁时取消封面加载：迟到的回调不许摸已销毁的服务 */
    fun release() {
        artworkLoad?.cancel()
        scope.cancel()
    }

    // ---------------------------------------------------------------- 构建

    private fun build(
        mediaSession: MediaSession,
        actionFactory: MediaNotification.ActionFactory,
    ): Notification {
        val player = mediaSession.player
        val metadata = player.currentMediaItem?.mediaMetadata
        val content = NotificationPaint.content(
            title = metadata?.title,
            artist = metadata?.artist,
            album = metadata?.albumTitle,
        )
        val artwork = artworkOf(metadata)
        // 缓冲中 isPlaying=false 但意图是播：图标按意图显示暂停
        val showPause = player.isPlaying || player.playWhenReady

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_music_note)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setSubText(content.subText)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            // 不能用 PRIORITY_LOW：国产 ROM 把低优先级当「静默通知」，无状态栏图标、锁屏不显示、
            // 息屏后被清掉且不再回来（真机 bug）。不打扰靠渠道级无声/无震动 + onlyAlertOnce，不靠降优先级。
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            // 播放中不可划掉（防锁屏清理/一键清除误杀播控）；暂停后可划，
            // 尊重用户「不要了」的明确动作。指纹含播放意图，翻转必重建。
            .setOngoing(showPause)
            // 前台服务通知立即展示，不走系统最长 10 秒的延迟展示窗口
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setColor(artwork?.accentColor ?: ThemeSettings.DEFAULT_ACCENT_ARGB)
            .setColorized(true)
            .addAction(
                actionFactory.createMediaAction(
                    mediaSession,
                    IconCompat.createWithResource(context, R.drawable.ic_notification_previous),
                    context.getString(R.string.yieyu_notification_prev),
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                ),
            )
            .addAction(
                actionFactory.createMediaAction(
                    mediaSession,
                    IconCompat.createWithResource(
                        context,
                        listOf(
                            R.drawable.ic_notification_play,
                            R.drawable.ic_notification_pause,
                        )[showPause.asBit()],
                    ),
                    context.getString(
                        listOf(
                            R.string.yieyu_notification_play,
                            R.string.yieyu_notification_pause,
                        )[showPause.asBit()],
                    ),
                    Player.COMMAND_PLAY_PAUSE,
                ),
            )
            .addAction(
                actionFactory.createMediaAction(
                    mediaSession,
                    IconCompat.createWithResource(context, R.drawable.ic_notification_next),
                    context.getString(R.string.yieyu_notification_next),
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                ),
            )
            .setStyle(
                MediaStyleNotificationHelper.MediaStyle(mediaSession)
                    .setShowActionsInCompactView(0, 1, 2),
            )
        artwork?.let { builder.setLargeIcon(it.bitmap) }
        contentIntent(mediaSession)?.let { builder.setContentIntent(it) }
        return builder.build()
    }

    /** 构建包一层：抛异常也不能没有通知。失败降级为同模板的最小通知。 */
    private fun safeBuild(
        mediaSession: MediaSession,
        actionFactory: MediaNotification.ActionFactory,
    ): Notification? = runCatching {
        build(mediaSession, actionFactory)
    }.getOrNull()

    /** 兜底：仍是 MediaStyle + 三动作，只是不碰封面解码；再失败才退到纯标题 */
    private fun fallback(
        mediaSession: MediaSession,
        actionFactory: MediaNotification.ActionFactory,
    ): Notification = runCatching {
        val metadata = mediaSession.player.currentMediaItem?.mediaMetadata
        val content = NotificationPaint.content(metadata?.title, metadata?.artist, metadata?.albumTitle)
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_music_note)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(
                mediaSession.player.isPlaying || mediaSession.player.playWhenReady,
            )
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(
                actionFactory.createMediaAction(
                    mediaSession,
                    IconCompat.createWithResource(context, R.drawable.ic_notification_previous),
                    context.getString(R.string.yieyu_notification_prev),
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                ),
            )
            .addAction(
                actionFactory.createMediaAction(
                    mediaSession,
                    IconCompat.createWithResource(context, R.drawable.ic_notification_play),
                    context.getString(R.string.yieyu_notification_play),
                    Player.COMMAND_PLAY_PAUSE,
                ),
            )
            .addAction(
                actionFactory.createMediaAction(
                    mediaSession,
                    IconCompat.createWithResource(context, R.drawable.ic_notification_next),
                    context.getString(R.string.yieyu_notification_next),
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                ),
            )
            .setStyle(
                MediaStyleNotificationHelper.MediaStyle(mediaSession)
                    .setShowActionsInCompactView(0, 1, 2),
            )
            .build()
    }.getOrElse {
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_music_note)
            .setContentTitle(NotificationPaint.UNKNOWN_TITLE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .build()
    }

    /** 通知点击进播放页：优先 sessionActivity（PlaybackService 已塞 EXTRA_
     * OPEN_PLAYER）；兜底自建时同样带上，契约只有一个版本。 */
    private fun contentIntent(mediaSession: MediaSession): PendingIntent? =
        mediaSession.sessionActivity ?: context.packageManager
            .getLaunchIntentForPackage(context.packageName)
            ?.let { intent ->
                intent.putExtra(PlaybackService.EXTRA_OPEN_PLAYER, true)
                intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                PendingIntent.getActivity(
                    context,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

    // ---------------------------------------------------------------- 封面

    /** 当前封面的缓存键：字节指纹优先，其次 URL；都没有就是没封面。 */
    private fun artworkKeyOf(metadata: MediaMetadata?): String? = when {
        metadata?.artworkData?.isNotEmpty() == true -> {
            val data = metadata.artworkData!!
            var hash = data.size
            val step = maxOf(1, data.size / 32)
            var i = 0
            while (i < data.size) {
                hash = hash * 31 + data[i]
                i += step
            }
            "data:$hash"
        }
        else -> metadata?.artworkUri?.toString()?.takeIf { it.isNotBlank() }?.let { "uri:$it" }
    }

    /** 取已就绪的封面（不触发网络）：字节在 metadata 里就解码一次并缓存，
     * URL 封面只认异步加载已完成的那张。都没就绪返回 null——系统模板无大图时排版依然标准，不画占位假图。 */
    private fun artworkOf(metadata: MediaMetadata?): Artwork? {
        val key = artworkKeyOf(metadata) ?: return null
        artworkEntry?.takeIf { it.first == key }?.let { return it.second }
        val data = metadata?.artworkData?.takeIf { it.isNotEmpty() } ?: return null
        return decodeArtwork(data)?.also { artworkEntry = key to it }
    }

    /** 封面只有 URL、还没图时异步补：走现有 ArtworkCache（磁盘命中或下载），到了且仍是当前曲就失效节流指纹、
     * 经服务受保护入口让 media3 换上新通知。 */
    private fun loadArtworkIfMissing(player: Player, metadata: MediaMetadata?) {
        val url = metadata?.artworkUri?.toString()?.takeIf { it.isNotBlank() } ?: return
        val key = "uri:$url"
        val alreadyHave = artworkEntry?.first == key ||
            metadata.artworkData?.isNotEmpty() == true ||
            artworkLoadUrl == url ||
            artworkFailedKey == key
        key.takeUnless { alreadyHave } ?: return
        val mediaId = player.currentMediaItem?.mediaId
        artworkLoad?.cancel()
        artworkLoadUrl = url
        artworkLoad = scope.launch {
            // CancellationException 必须放行：被换歌取消不是封面失败，
            // 吞掉会把好图记进失败缓存、还会摸已销毁的服务
            val loaded = try {
                // 文件管道优先：content/file URI 直接解码原图文件；
                // 远程 URL 先落盘缓存再按文件解码，全程不经 Binder 字节
                val uri = android.net.Uri.parse(url)
                val file = when (uri.scheme) {
                    "http", "https" -> artworkCache.ensureFile(url, artworkSource)
                    else -> null
                }
                withContext(Dispatchers.Default) {
                    when {
                        file != null -> decodeArtworkFile(file)
                        uri.scheme == "file" -> uri.path?.let { decodeArtworkFile(java.io.File(it)) }
                        uri.scheme == "content" -> decodeArtworkUri(uri)
                        else -> null
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            url.takeIf { it == artworkLoadUrl }
                ?.let { artworkLoadUrl = null }
            val artwork = loaded ?: run {
                // 记失败：下次 createNotification 不再为同一张坏图
                // 重打下载+解码；换歌（key 变）自然重试
                artworkFailedKey = key
                return@launch
            }
            artworkFailedKey = null
            artworkEntry = key to artwork
            val request = lastRequest ?: return@launch
            val current = request.session.player.currentMediaItem
            // current 为空 = 队列已清空/会话重置，补到的封面无处可贴，直接丢弃
            current?.takeIf {
                it.mediaId == mediaId &&
                    it.mediaMetadata.artworkUri?.toString() == url
            } ?: return@launch
            throttle.invalidate()
            // 经服务受保护入口重发：后台完成时直调 callback 会强启
            // 前台服务被系统拒绝崩进程（见构造参数注释）
            requestNotificationUpdate()
        }
    }

    /** 按文件解码原图（文件管道，不经 Binder 字节） */
    private fun decodeArtworkFile(file: java.io.File): Artwork? = runCatching {
        file.takeIf { it.isFile }
            ?.let { decodeArtwork(it.readBytes()) }
    }.getOrNull()

    /** 按 content URI 解码原图（FileProvider 管道） */
    private fun decodeArtworkUri(uri: android.net.Uri): Artwork? = runCatching {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return@runCatching null
        decodeArtwork(bytes)
    }.getOrNull()

    /** 采样解码到大图尺寸 + 缩略采样取色；坏字节返回 null 而不是抛。 */
    private fun decodeArtwork(data: ByteArray): Artwork? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        bounds.takeIf { it.outWidth > 0 && it.outHeight > 0 }
            ?: return@runCatching null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ARTWORK_TARGET_PX) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            data,
            0,
            data.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return@runCatching null
        val (targetW, targetH) = NotificationArtworkSize.target(
            decoded.width, decoded.height, ARTWORK_TARGET_PX,
        )
        val bitmap = decoded
            .takeIf { targetW == it.width && targetH == it.height }
            ?: Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                .also { scaled ->
                    scaled.takeUnless { it === decoded }
                        ?.let { decoded.recycle() }
                }
        val thumb = Bitmap.createScaledBitmap(bitmap, ACCENT_SAMPLE_PX, ACCENT_SAMPLE_PX, true)
        val pixels = IntArray(ACCENT_SAMPLE_PX * ACCENT_SAMPLE_PX)
        thumb.getPixels(pixels, 0, ACCENT_SAMPLE_PX, 0, 0, ACCENT_SAMPLE_PX, ACCENT_SAMPLE_PX)
        thumb.takeUnless { it === bitmap }?.recycle()
        Artwork(bitmap, NotificationPaint.accentColor(pixels))
    }.getOrNull()

    // ---------------------------------------------------------------- 渠道

    private fun createChannel() {
        // 渠道被用户关成"无"时同 ID 救不回来（见 ChannelGuard），这里只保证存在。
        ChannelGuard.ensure(
            context = context,
            channelId = CHANNEL_ID,
            name = "播放控制",
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            description = "显示当前播放并控制播放/暂停",
        )
        // 退役渠道清掉，免得系统设置里多个同名「播放控制」让用户开错
        ChannelGuard.deleteChannels(context, LEGACY_CHANNEL_IDS)
    }

    companion object {
        // v2：旧渠道若被用户关成 NONE，同 ID 重建恢复原设置救不回来，只能迁新 ID 一次 v3：
        // v2 是 IMPORTANCE_LOW，国产 ROM 当静默通知藏锁屏/状态栏；已存在渠道的重要性程序改不了。
        const val CHANNEL_ID = "yieyu_playback_v3"
        private val LEGACY_CHANNEL_IDS = listOf("yieyu_playback", "yieyu_playback_v2")
        const val NOTIFICATION_ID = 1001

        /** 大图目标边长：通知/锁屏全尺寸高清（原图 ≤1024 不采样降质） */
        private const val ARTWORK_TARGET_PX = 1024
        private const val ACCENT_SAMPLE_PX = 32
    }
}

/** 通知封面目标尺寸（纯逻辑单测守）：最长边封顶、等比、不放大 */
internal object NotificationArtworkSize {
    fun target(width: Int, height: Int, maxPx: Int): Pair<Int, Int> =
        maxOf(width, height).takeIf { it > maxPx && it > 0 }?.let { longest ->
            val scale = maxPx.toFloat() / longest
            maxOf(1, (width * scale).toInt()) to
                maxOf(1, (height * scale).toInt())
        } ?: (width to height)
}
