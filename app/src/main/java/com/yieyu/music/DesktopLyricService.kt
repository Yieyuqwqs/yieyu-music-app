package com.yieyu.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.domain.util.LyricMessages
import com.yieyu.core.domain.util.LyricTiming
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.NowPlayingLyric
import com.yieyu.core.player.NowPlayingLyricStore
import com.yieyu.core.player.PlaybackState
import com.yieyu.core.ui.lyricTypeface
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * 桌面歌词悬浮窗 Service。
 *
 * 为什么独立 Service、不塞进 PlaybackService：
 * - PlaybackService 在 core/player，桌面歌词的样式存储/设置 UI 在 app 层，
 *   塞进去会让 core 反向依赖 app；
 * - 悬浮窗生命周期（权限被收回、用户从通知栏关、锁定穿透）与播放会话无关，
 *   独立启停不影响后台播放与媒体通知；
 * - 前台类型仍用 mediaPlayback：它本质是播放的伴随显示，且避免
 *   specialUse 在新系统上的额外声明/审核面。
 *
 * 数据源：播放状态读 [MusicPlayer]，歌词读共享的 [NowPlayingLyricStore]
 * （与播放页同一份，不重复请求歌词接口）；样式读 [DesktopLyricStore]，
 * 字体族复用主题歌词字体。悬浮窗用原生 View 而非 Compose——
 * overlay 里挂 Compose 需要自己补 Lifecycle/ViewModelStore owner，
 * 两行文字不值得这份复杂度。
 *
 * 行为：无当前曲时摘掉窗口（Service 与通知保留，等下一首）；暂停时保留
 * 显示并变暗、逐字进度冻结；无歌词显示歌名 + 状态行；切歌先清旧行。
 */
@AndroidEntryPoint
class DesktopLyricService : Service() {

    @Inject
    lateinit var player: MusicPlayer

    @Inject
    lateinit var lyricStore: NowPlayingLyricStore

    @Inject
    lateinit var themeRepository: ThemeSettingsRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private var rootView: LinearLayout? = null
    private var currentLineView: TextView? = null
    private var nextLineView: TextView? = null
    private var toolbarView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attached = false

    private var playback: PlaybackState = PlaybackState()
    private var snapshot: NowPlayingLyric = NowPlayingLyric()
    private var style: DesktopLyricSettings = DesktopLyricSettings()
    private var theme: ThemeSettings = ThemeSettings()

    // 逐字进度外推：positionMs 约 250ms 一帧，帧间按倍速线性外推才不跳字
    private var basePositionMs: Long = 0L
    private var baseElapsedMs: Long = SystemClock.elapsedRealtime()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DesktopLyricStore.init(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        style = DesktopLyricStore.settings.value
        theme = themeRepository.settings.value
        createNotificationChannel()
        startForegroundWithNotification()
        DesktopLyricStore.setRunning(true)
        buildOverlayView()
        observeState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_LOCK -> {
                DesktopLyricStore.update(this) { it.copy(locked = !it.locked) }
                // 锁定状态变了，通知上的按钮文案同步刷新
                notifyForeground()
            }
            ACTION_STOP -> {
                DesktopLyricStore.update(this) { it.copy(enabled = false) }
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // 权限在启动前已被收回（设置页检查与启动之间的竞态）：不挂窗、不假装开着
        if (!DesktopLyricPermission.canDrawOverlays(this)) {
            DesktopLyricStore.update(this) { it.copy(enabled = false) }
            stopSelf()
            return START_NOT_STICKY
        }
        render()
        // 被系统杀掉后不自动复活悬浮窗：用户期望状态还在设置里，
        // 下次进设置页/手动打开时恢复，避免后台偷偷弹窗
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        detachOverlay()
        DesktopLyricStore.setRunning(false)
        scope.cancel()
        super.onDestroy()
    }

    private fun observeState() {
        scope.launch {
            player.state.collect {
                playback = it
                render()
            }
        }
        scope.launch {
            lyricStore.snapshot.collect {
                snapshot = it
                render()
            }
        }
        scope.launch {
            combine(
                DesktopLyricStore.settings,
                themeRepository.settings,
            ) { s, t -> s to t }.collect { (s, t) ->
                style = s
                theme = t
                applyStyle()
                render()
            }
        }
        scope.launch {
            player.positionMs.collect { position ->
                basePositionMs = position
                baseElapsedMs = SystemClock.elapsedRealtime()
                if (!playback.isPlaying) render()
            }
        }
        // 逐字上色节拍：播放中 20fps 外推渲染；暂停时不空转
        scope.launch {
            while (true) {
                delay(TICK_MS)
                if (playback.isPlaying && attached) render()
            }
        }
    }

    private fun currentPositionMs(): Long {
        if (!playback.isPlaying) return basePositionMs
        val elapsed = SystemClock.elapsedRealtime() - baseElapsedMs
        return basePositionMs + (elapsed * playback.speed).toLong()
    }

    // ---- 悬浮窗 View ----

    private fun buildOverlayView() {
        val density = resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density).toInt()

        val current = TextView(this).apply {
            gravity = Gravity.CENTER
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        val next = TextView(this).apply {
            gravity = Gravity.CENTER
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        val lockButton = toolbarButton("锁定") {
            DesktopLyricStore.update(this) { it.copy(locked = true) }
            notifyForeground()
        }
        val closeButton = toolbarButton("关闭") {
            DesktopLyricStore.update(this) { it.copy(enabled = false) }
            stopSelf()
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(lockButton)
            addView(closeButton)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(8f), dp(14f), dp(10f))
            addView(toolbar)
            addView(current)
            addView(next)
            setOnTouchListener { _, event -> onDragTouch(event) }
        }
        currentLineView = current
        nextLineView = next
        toolbarView = toolbar
        rootView = root

        val screenWidth = resources.displayMetrics.widthPixels
        layoutParams = WindowManager.LayoutParams(
            screenWidth - dp(24f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            overlayFlags(locked = style.locked),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (style.windowX >= 0) style.windowX else dp(12f)
            y = if (style.windowY >= 0) style.windowY else dp(120f)
        }
        applyStyle()
    }

    private fun toolbarButton(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.WHITE)
            val density = resources.displayMetrics.density
            setPadding(
                (10 * density).toInt(),
                (3 * density).toInt(),
                (10 * density).toInt(),
                (3 * density).toInt(),
            )
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.argb(90, 255, 255, 255))
            }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            params.marginStart = (8 * density).toInt()
            layoutParams = params
            setOnClickListener { onClick() }
        }

    @Suppress("DEPRECATION")
    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            // API 24/25 没有 TYPE_APPLICATION_OVERLAY，旧类型在有权限时仍可用
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun overlayFlags(locked: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (locked) {
            // 锁定 = 触摸完全穿透，解锁只能走通知栏/设置
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return flags
    }

    private fun applyStyle() {
        val root = rootView ?: return
        val density = resources.displayMetrics.density
        root.background = GradientDrawable().apply {
            cornerRadius = 16f * density
            setColor(
                Color.argb(
                    (style.backgroundAlpha * 255).toInt().coerceIn(0, 255),
                    0,
                    0,
                    0,
                ),
            )
        }
        currentLineView?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, style.fontSizeSp)
            typeface = theme.lyricTypeface(this@DesktopLyricService, bold = true)
        }
        nextLineView?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, style.fontSizeSp * 0.82f)
            typeface = theme.lyricTypeface(this@DesktopLyricService, bold = false)
        }
        toolbarView?.visibility = if (style.locked) View.GONE else View.VISIBLE
        layoutParams?.let { params ->
            params.flags = overlayFlags(locked = style.locked)
            if (style.windowX < 0 || style.windowY < 0) {
                // 设置页「重置位置」：立刻回到默认位置，不用重启悬浮窗
                params.x = (12f * density).toInt()
                params.y = (120f * density).toInt()
            }
            if (attached) {
                runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragStartWindowX = 0
    private var dragStartWindowY = 0

    private fun onDragTouch(event: MotionEvent): Boolean {
        if (style.locked) return false
        val params = layoutParams ?: return false
        val root = rootView ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartRawX = event.rawX
                dragStartRawY = event.rawY
                dragStartWindowX = params.x
                dragStartWindowY = params.y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val metrics = resources.displayMetrics
                params.x = (dragStartWindowX + (event.rawX - dragStartRawX).toInt())
                    .coerceIn(0, (metrics.widthPixels - params.width).coerceAtLeast(0))
                params.y = (dragStartWindowY + (event.rawY - dragStartRawY).toInt())
                    .coerceIn(0, (metrics.heightPixels - 120).coerceAtLeast(0))
                if (attached) {
                    runCatching { windowManager.updateViewLayout(root, params) }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 松手才落盘位置，不在拖动中每帧写偏好
                DesktopLyricStore.update(this) {
                    it.copy(windowX = params.x, windowY = params.y)
                }
                return true
            }
        }
        return false
    }

    private fun attachOverlay() {
        if (attached) return
        val root = rootView ?: return
        val params = layoutParams ?: return
        try {
            windowManager.addView(root, params)
            attached = true
        } catch (e: Exception) {
            // 权限被收回等：如实关掉期望状态，不留一个「开着但没窗」的假状态
            DesktopLyricStore.update(this) { it.copy(enabled = false) }
            stopSelf()
        }
    }

    private fun detachOverlay() {
        if (!attached) return
        rootView?.let { runCatching { windowManager.removeView(it) } }
        attached = false
    }

    // ---- 渲染 ----

    private fun render() {
        val song = playback.currentSong
        if (song == null) {
            // 无当前曲：摘窗（不挡桌面），Service/通知保留等下一首
            detachOverlay()
            return
        }
        attachOverlay()
        val currentView = currentLineView ?: return
        val nextView = nextLineView ?: return
        val dimAlpha = if (playback.isPlaying) 1f else 0.84f
        currentView.alpha = dimAlpha
        nextView.alpha = dimAlpha

        // 快照与当前曲对不上（切歌瞬间歌词还没跟上）：只显示歌名，不串旧歌词
        val lyric = if (snapshot.songKey == songKey(song)) {
            snapshot.lyric
        } else {
            null
        }
        val lines = lyric?.lines.orEmpty()
        if (lines.isEmpty()) {
            currentView.text = song.title
            currentView.setTextColor(style.highlightArgb)
            nextView.text = when {
                snapshot.failed && snapshot.songKey == songKey(song) -> LyricMessages.LOAD_FAILED
                snapshot.loading || lyric == null -> "歌词加载中…"
                else -> "暂无歌词"
            }
            nextView.setTextColor(withAlpha(style.textArgb, 0.75f))
            return
        }

        val position = currentPositionMs()
        val activeIndex = lines.indexOfLast { it.timeMs <= position }
        val currentLine = lines.getOrNull(activeIndex)
        val nextLine = lines.getOrNull(activeIndex + 1)

        if (currentLine == null) {
            // 前奏：第一行弱显预告，下一行给第二行
            currentView.text = lines.first().text
            currentView.setTextColor(withAlpha(style.textArgb, 0.65f))
            nextView.text = lines.getOrNull(1)?.text.orEmpty()
        } else {
            currentView.text = wordedSpannable(currentLine, position)
            nextView.text = nextLine?.text.orEmpty()
        }
        nextView.setTextColor(withAlpha(style.textArgb, 0.75f))
        nextView.visibility = if (nextView.text.isNullOrEmpty()) {
            View.GONE
        } else {
            View.VISIBLE
        }
    }

    /** 逐字进度高亮：每个字符按进度在文字色与高亮色之间插值；无逐字时间整行高亮 */
    private fun wordedSpannable(
        line: com.yieyu.core.domain.model.LyricLine,
        positionMs: Long,
    ): CharSequence {
        if (line.words.isEmpty()) {
            return SpannableString(line.text).apply {
                setSpan(
                    ForegroundColorSpan(style.highlightArgb),
                    0,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        val builder = StringBuilder()
        val spans = mutableListOf<Triple<Int, Int, Int>>()
        line.words.forEachIndexed { index, word ->
            val end = LyricTiming.wordEndMs(
                startMs = word.startMs,
                durationMs = word.durationMs,
                nextStartMs = line.words.getOrNull(index + 1)?.startMs,
            )
            val progress = LyricTiming.wordProgress(positionMs, word.startMs, end)
            word.text.forEachIndexed { charIndex, ch ->
                val charProgress =
                    LyricTiming.charProgress(progress, charIndex, word.text.length)
                val start = builder.length
                builder.append(ch)
                spans += Triple(
                    start,
                    builder.length,
                    lerpColor(style.textArgb, style.highlightArgb, charProgress),
                )
            }
        }
        return SpannableString(builder.toString()).apply {
            spans.forEach { (start, end, color) ->
                setSpan(
                    ForegroundColorSpan(color),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
    }

    private fun songKey(song: com.yieyu.core.domain.model.Song): String =
        "${song.source.name}|${song.id}"

    private fun withAlpha(argb: Int, alpha: Float): Int =
        Color.argb(
            (alpha.coerceIn(0f, 1f) * 255).toInt(),
            Color.red(argb),
            Color.green(argb),
            Color.blue(argb),
        )

    private fun lerpColor(from: Int, to: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        fun channel(a: Int, b: Int): Int = (a + (b - a) * f).toInt()
        return Color.rgb(
            channel(Color.red(from), Color.red(to)),
            channel(Color.green(from), Color.green(to)),
            channel(Color.blue(from), Color.blue(to)),
        )
    }

    // ---- 前台通知（开关/锁定入口） ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "桌面歌词",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "桌面歌词悬浮窗的开关与锁定" },
        )
    }

    private fun buildNotification(): Notification {
        val openApp = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(
                this,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        fun serviceAction(action: String, requestCode: Int): PendingIntent =
            PendingIntent.getService(
                this,
                requestCode,
                Intent(this, DesktopLyricService::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle("桌面歌词已开启")
            .setContentText(
                if (style.locked) {
                    "已锁定（触摸穿透），点「解锁」恢复拖动"
                } else {
                    "拖动悬浮窗调整位置，锁定后触摸穿透"
                },
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(
                0,
                if (style.locked) "解锁" else "锁定",
                serviceAction(ACTION_TOGGLE_LOCK, 1),
            )
            .addAction(0, "关闭桌面歌词", serviceAction(ACTION_STOP, 2))
            .build()
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notifyForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    companion object {
        const val ACTION_TOGGLE_LOCK = "com.yieyu.action.desktop_lyric.TOGGLE_LOCK"
        const val ACTION_STOP = "com.yieyu.action.desktop_lyric.STOP"
        private const val CHANNEL_ID = "desktop_lyric"
        private const val NOTIFICATION_ID = 0xD35C
        private const val TICK_MS = 50L
    }
}
