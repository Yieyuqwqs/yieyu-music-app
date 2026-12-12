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

/**
 * 后台播放服务（MediaLibraryService，兼 Android Auto 入口）：
 * 1. 把全局唯一的 ExoPlayer 交给 MediaLibrarySession，切后台继续播；
 * 2. 自研 Provider 生成系统 MediaStyle 通知（封面大图 + 三动作 + 取色），
 *    因为队列是真实的 ExoPlayer playlist，所以通知栏切歌可用；
 * 3. 浏览树（收藏 / 我的歌单 / 最近播放 / 搜索）在 [YieyuLibraryCallback]，
 *    车机点播拦截后走引擎现有队列逻辑，见那边的类注释。
 *
 * 从 MediaSessionService 升级到 MediaLibraryService 对现有链路是透明的：
 * MediaLibrarySession 是 MediaSession 子类，SessionMusicPlayer 的
 * MediaController 连接与通知都不变；
 * 只是多了 MediaBrowser（车机）能连进来读浏览树。
 * 资料库/搜索只依赖 domain 接口，绑定在 core:network，
 * core:player 编译期不反向依赖 network。
 */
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

    /**
     * 已用占位通知手动前台化（兑现手动 startForegroundService 的
     * 5 秒契约，见 [onStartCommand]）。播放意图消失时要自己降级：
     * media3 内部不知道这次前台化，不会替我们 stopForeground，
     * 不降级就是暂停/失败后前台服务与占位通知一直挂着。
     */
    private var manualForeground = false

    /**
     * 息屏期间国产 ROM 清掉媒体通知、或用户划掉前台服务通知后，
     * 播放状态不变 media3 不会自己补发，锁屏/状态栏就一直没有播控
     * （真机 bug）。亮屏/解锁是天然的恢复点：事件驱动、幂等同 ID 重发，
     * 不轮询、不保活刷通知。系统广播不受 exported 限制，仍显式声明
     * NOT_EXPORTED（targetSdk 35 动态注册必须声明）。
     */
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
        // Provider 重发通知一律回调 updateNotificationSafely，不直调
        // media3 的 callback（后台强启前台服务崩进程，见那边注释）。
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
                // SINGLE_TOP 保证已在前台时走 onNewIntent 而不是叠一个新实例。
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

        // 手动前台化的降级收口：意图消失（暂停/解析失败/停播）就
        // detach 占位通知，队列空了连通知一起摘。真播起来时
        // media3 已用正式通知同 ID 接管，detach 保留它不闪烁。
        serviceScope.launch {
            musicPlayer.state.collect { state ->
                if (!manualForeground || state.playWhenReady) return@collect
                manualForeground = false
                runCatching { stopForeground(STOP_FOREGROUND_DETACH) }
                if (state.queue.isEmpty()) notificationProvider?.cancelNotification()
            }
        }
    }

    /**
     * 手动 startForegroundService（[PlaybackServiceStarter] 标记的
     * intent）必须在约 5 秒内 startForeground，否则系统抛
     * ForegroundServiceDidNotStartInTimeException 崩进程。
     * media3 只在 playWhenReady 且 READY/BUFFERING 时才前台化：
     * 解析窗口（queuePending 重试/恢复）超过 5 秒、或首曲解析
     * 失败时它永远不会前台化——契约只能服务自己同步兑现。
     * 占位通知与正式通知同 ID，media3 接管时原地替换。
     * media3 自己 startForegroundService 的 intent 无此标记，
     * 走 super 由它自己的通知管理器前台化，不重复插手。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_FOREGROUND_START) {
            val song = musicPlayer.state.value.currentSong
            val notification = notificationProvider?.foregroundPlaceholder(
                title = song?.title,
                artist = song?.artist,
                contentIntent = mediaSession?.sessionActivity,
            )
            if (notification != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        YieyuMediaNotificationProvider.NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                } else {
                    startForeground(
                        YieyuMediaNotificationProvider.NOTIFICATION_ID,
                        notification,
                    )
                }
                manualForeground = true
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(
        controllerInfo: MediaSession.ControllerInfo,
    ): MediaLibrarySession? = mediaSession

    /**
     * 有队列且处于可播/暂停态时幂等重发一次媒体通知（同 ID 更新不闪烁）。
     * IDLE/ENDED 时 media3 本来就该收起通知，这里不跟它对着干；
     * 1.5 秒内重复触发（亮屏+解锁、连点播放）只发一次，主线程零重活：
     * 指纹未变时 Provider 直接复用缓存的通知对象。
     */
    fun refreshNotificationIfNeeded() {
        val player = mediaSession?.player ?: return
        if (player.mediaItemCount == 0) return
        if (player.playbackState !in FOREGROUND_STATES) return
        // 没发过通知就不凭空造：亮屏不该给暂停的队列突然挂一条播控
        if (notificationProvider?.hasPostedNotification != true) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotificationRefreshMs < REFRESH_DEDUPE_MS) return
        lastNotificationRefreshMs = now
        updateNotificationSafely()
    }

    /**
     * 通知重发的唯一入口（Provider 封面补图/亮屏恢复都走这里）。
     *
     * 为什么不能直调 Provider 的 callback：media3 的
     * MediaNotificationManager.onNotificationChanged 内部直接
     * startForegroundService 且无人捕获，Android 12+ 后台
     * （mAllowStartForeground=false）抛
     * ForegroundServiceStartNotAllowedException 整进程崩——
     * 2026-12-12 真机崩溃栈顶就是封面下载完成协程。
     * media3 自己的事件链走 onUpdateNotificationInternal 是有捕获的；
     * 这里对齐它：经 [onUpdateNotification] 重发，前台化被拒就降级
     * 普通通知保播控，不强启、不崩。用户回前台手势点播时
     * PlaybackServiceStarter + media3 事件会正常前台化接管。
     *
     * 必须在主线程同步执行：media3 内部 postOrRun 到播放器主 Looper，
     * 同步时异常才落进这里的 runCatching；异步投递会把异常甩到
     * Handler 上无人接。serviceScope 是 Main.immediate——主线程调用
     * 内联执行，非主线程投递回主线程后同样同步，两种都安全；
     * 服务销毁后 scope 已取消，迟到请求自然无事发生。
     */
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
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        isRunning = false
        if (liveInstance === this) liveInstance = null
        runCatching { unregisterReceiver(screenReceiver) }
        // 封面加载协程随服务一起停：迟到完成不许摸已销毁的服务
        notificationProvider?.release()
        notificationProvider = null
        clearListener()
        serviceScope.cancel()
        mediaSession?.run {
            // 播放器是全局单例：只释放会话，不 pause、不 release ExoPlayer。
            // 服务被系统回收时无条件 pause 会清掉 playWhenReady，
            // 服务重建后无法续播；暂停决策归用户动作/onTaskRemoved。
            release()
        }
        mediaSession = null
        libraryCallback = null
        super.onDestroy()
    }

    companion object {
        /**
         * 服务是否活着，由 onCreate/onDestroy 维护——进程内的唯一真相，
         * [PlaybackServiceStarter] 靠它防重复启动（服务不活 → 通知永远不会有）。
         */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** 活着的服务实例（同进程）：启动器靠它在「服务在、通知没了」时重发 */
        @Volatile
        private var liveInstance: PlaybackService? = null

        /**
         * 服务已活但通知可能已被 ROM 清掉/用户划掉时，事件驱动重发一次。
         * 同进程直调，不发广播不轮询；服务不活时无事发生（启动器负责拉起）。
         */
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
