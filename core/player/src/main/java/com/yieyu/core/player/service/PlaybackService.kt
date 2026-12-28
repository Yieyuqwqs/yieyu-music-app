package com.yieyu.core.player.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.yieyu.core.domain.repository.ArtworkSource
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.util.PlaybackIntents
import com.yieyu.core.player.ExoMusicPlayer
import com.yieyu.core.player.artwork.ArtworkCache
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 后台播放服务（MediaLibraryService，兼 Android Auto 入口）：
 * 把全局唯一的 ExoPlayer 交给 MediaLibrarySession，切后台继续播。 */
@AndroidEntryPoint
class PlaybackService : MediaLibraryService() {

    @Inject
    lateinit var musicPlayer: ExoMusicPlayer

    @Inject
    lateinit var libraryRepository: LibraryRepository

    @Inject
    lateinit var musicRepository: MusicRepository

    @Inject
    lateinit var artworkCache: ArtworkCache

    @Inject
    lateinit var artworkSource: ArtworkSource

    private var mediaSession: MediaLibrarySession? = null
    private var libraryCallback: YieyuLibraryCallback? = null
    private var notificationProvider: YieyuMediaNotificationProvider? = null

    /** 上次事件驱动重发通知的时刻：亮屏+解锁连发两个广播，只重发一次 */
    private var lastNotificationRefreshMs = 0L

    /** 已用占位通知手动前台化（兑现手动 startForegroundService 的 5 秒契约，
     * 见 [onStartCommand]）。 */
    private var manualForeground = false

    /** 息屏期间国产 ROM 清掉媒体通知、或用户划掉前台服务通知后，播放状态不变 media3 不会自己补发，
     * 锁屏/状态栏就一直没有播控（真机 bug）。 */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshNotificationIfNeeded()
        }
    }

    /** 搜索/资料库通知的协程域；随服务销毁取消，不泄漏到下一次服务实例 */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        liveInstance = this
        // 媒体通知：系统 MediaStyle + 封面大图/取色，封面管线与播放侧共用同一缓存。
        val provider = YieyuMediaNotificationProvider(
            this,
            artworkCache,
            artworkSource,
            requestNotificationUpdate = ::updateNotificationSafely,
        )
        notificationProvider = provider
        setMediaNotificationProvider(provider)
        // media3 自己事件链前台化被系统拒绝时它只回调这里、不崩；
        // 降级发普通通知保播控，用户回前台手势点播再正常前台化。
        setListener(object : MediaSessionService.Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                notificationProvider?.postPlainNotification()
            }
        })
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        val sessionActivity: PendingIntent? = packageManager

            .getLaunchIntentForPackage(packageName)
            ?.let { intent ->
                // 通知点击直达播放页：extra 契约（app 组 MainActivity 接，
                // onCreate/onNewIntent 读 EXTRA_OPEN_PLAYER=true 后导航到播放页并消费掉）。
                intent.putExtra(EXTRA_OPEN_PLAYER, true)
                intent.addFlags(
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
                PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

        val callback = YieyuLibraryCallback(
            ownPackage = packageName,
            player = musicPlayer,
            library = libraryRepository,
            musicRepository = musicRepository,
            scope = serviceScope,
        )
        libraryCallback = callback
        mediaSession = MediaLibrarySession.Builder(this, musicPlayer.player, callback)
            .apply { sessionActivity?.let { setSessionActivity(it) } }
            .build()

        // 资料库变化（收藏/歌单/最近播放增删、冷启动读盘补上）→
        // 通知已订阅的车机浏览器刷新对应节点（指纹过滤在 callback 里）
        serviceScope.launch {
            libraryRepository.snapshot.collect {
                val session = mediaSession ?: return@collect
                libraryCallback?.onLibraryChanged(session)
            }
        }

        // 通知链的开关是「有没有 controller 连进来」。现在由 SessionMusicPlayer（UI 入口）
        // 主动连会话，服务这边不再自连——自连只是把症状盖住，遥控永远接不上。

        // 手动前台化的降级收口：意图消失（暂停/解析失败/停播）就 detach 占位通知，
        // 队列空了连通知一起摘。真播起来时 media3 已用正式通知同 ID 接管，detach 保留它不闪烁。
        serviceScope.launch {
            musicPlayer.state.collect { state ->
                state.takeIf { manualForeground && !it.playWhenReady }
                    ?.let {
                        manualForeground = false
                        runCatching {
                            stopForeground(STOP_FOREGROUND_DETACH)
                        }
                        it.queue.takeIf { queue -> queue.isEmpty() }
                            ?.let {
                                notificationProvider?.cancelNotification()
                            }
                    }
            }
        }
    }

    /** 手动 startForegroundService（[PlaybackServiceStarter] 标记的
     * intent）必须在约 5 秒内 startForeground。 */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.takeIf { it.action == ACTION_FOREGROUND_START }?.let {
            val song = musicPlayer.state.value.currentSong
            notificationProvider?.foregroundPlaceholder(
                title = song?.title,
                artist = song?.artist,
                contentIntent = mediaSession?.sessionActivity,
            )?.let { notification ->
                Build.VERSION.SDK_INT
                    .takeIf { sdk -> sdk >= Build.VERSION_CODES.Q }
                    ?.let {
                        startForeground(
                            YieyuMediaNotificationProvider.NOTIFICATION_ID,
                            notification,
                            ServiceInfo
                                .FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                        )
                    } ?: startForeground(
                    YieyuMediaNotificationProvider.NOTIFICATION_ID,
                    notification,
                )
                manualForeground = true
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /** 第一道门：非自家且非系统可信的调用方连会话都不给（onConnect 再兜一层） */
    override fun onGetSession(
        controllerInfo: MediaSession.ControllerInfo,
    ): MediaLibrarySession? = mediaSession.takeIf {
        controllerInfo.packageName == packageName || controllerInfo.isTrusted
    }

    /** 有队列且处于可播/暂停态时幂等重发一次媒体通知（同 ID 更新不闪烁）。 */
    fun refreshNotificationIfNeeded() {
        // 没发过通知就不凭空造：亮屏不该给暂停的队列突然挂一条播控
        mediaSession?.player?.takeIf {
            it.mediaItemCount > 0 &&
                it.playbackState in FOREGROUND_STATES &&
                notificationProvider?.hasPostedNotification == true
        } ?: return
        val now = SystemClock.elapsedRealtime()
            .takeIf { it - lastNotificationRefreshMs >= REFRESH_DEDUPE_MS }
            ?: return
        lastNotificationRefreshMs = now
        updateNotificationSafely()
    }

    /** 通知重发的唯一入口（Provider 封面补图/亮屏恢复都走这里）。 */
    private fun updateNotificationSafely() {
        serviceScope.launch {
            val session = mediaSession ?: return@launch
            val player = session.player
            // 与 media3 shouldRunInForeground 同口径：意图播 + 可播/缓冲
            val foregroundRequired = player.playWhenReady &&
                player.playbackState in FOREGROUND_STATES
            runCatching { onUpdateNotification(session, foregroundRequired) }
                .onFailure { error ->
                    when (error) {
                        // 前台化被系统拒绝（后台启动限制）：降级普通通知
                        is IllegalStateException ->
                            notificationProvider?.postPlainNotification()
                        else -> throw error
                    }
                }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        mediaSession?.player?.takeIf {
            it.playWhenReady && it.mediaItemCount > 0
        } ?: stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        liveInstance?.takeIf { it === this }?.let { liveInstance = null }
        runCatching { unregisterReceiver(screenReceiver) }
        // 封面加载协程随服务一起停：迟到完成不许摸已销毁的服务
        notificationProvider?.release()
        notificationProvider = null
        clearListener()
        serviceScope.cancel()
        mediaSession?.run {
            // 播放器是全局单例：只释放会话，不 pause、不 release ExoPlayer。
            release()
        }
        mediaSession = null
        libraryCallback = null
        super.onDestroy()
    }

    companion object {
        /** 服务是否活着，由 onCreate/onDestroy 维护——进程内的唯一真相，
         * [PlaybackServiceStarter] 靠它防重复启动（服务不活 → 通知永远不会有）。 */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** 活着的服务实例（同进程）：启动器靠它在「服务在、通知没了」时重发 */
        @Volatile
        private var liveInstance: PlaybackService? = null

        /** 服务已活但通知可能已被 ROM 清掉/用户划掉时，事件驱动重发一次。同进程直调，不发广播不轮询；
         * 服务不活时无事发生（启动器负责拉起）。 */
        fun requestNotificationRefresh() {
            liveInstance?.refreshNotificationIfNeeded()
        }

        private const val REFRESH_DEDUPE_MS = 1_500L

        /** 可播/缓冲才谈得上前台化与通知重发（与 media3 同口径） */
        private val FOREGROUND_STATES = setOf(Player.STATE_READY, Player.STATE_BUFFERING)

        /** 通知点击带此 extra（true）= 打开播放页；MainActivity 消费后应 removeExtra */
        const val EXTRA_OPEN_PLAYER = PlaybackIntents.EXTRA_OPEN_PLAYER

        /** 手动 FGS 标记：启动器打上，服务据此同步前台化兑现 5 秒契约 */
        const val ACTION_FOREGROUND_START = "com.yieyu.action.playback.FOREGROUND_START"
    }
}
