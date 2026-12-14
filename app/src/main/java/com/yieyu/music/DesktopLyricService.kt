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
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.yieyu.core.domain.lyric.lyricFeatherFactor
import com.yieyu.core.domain.lyric.lyricFeatherHalfWidthPx
import com.yieyu.core.domain.lyric.lyricGraphemes
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.model.lyricEffects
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
 *
 * 触摸模型（真机 bug 修复）：歌词窗**恒**带 FLAG_NOT_TOUCHABLE——
 * 未锁定时也不拦截，歌词底下别的 App 照常可点；唯一可交互的是歌词
 * 上方一个独立的小把手窗（拖动 + 锁定按钮）。锁定后把手窗直接摘掉，
 * 全穿透，解锁走通知栏「解锁」或设置页开关（两条路径都不依赖把手，
 * 不会锁死）。旧实现未锁定时整窗近屏宽、根布局吃全部拖动触摸，
 * 那块区域别的软件点不到，就是这个 bug 的根因。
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
    private var lyricView: LinearLayout? = null
    private var handleView: LinearLayout? = null
    private var currentLineView: TextView? = null
    private var nextLineView: TextView? = null
    private var lyricParams: WindowManager.LayoutParams? = null
    private var handleParams: WindowManager.LayoutParams? = null
    private var lyricAttached = false
    private var handleAttached = false
    private var hasSong = false
    private var stopping = false

    // 逐字高亮缓存：同一行内只原地换 span 颜色 + invalidate，
    // 不 setText、不 relayout、不动窗口尺寸；换行才重建并 setText 一次
    private var wordedLineKey: String? = null
    private var wordedSpannable: SpannableString? = null
    private val wordedSpans = mutableListOf<ForegroundColorSpan>()
    private val wordedSpanColors = mutableListOf<Int>()

    // applyStyle 守卫：设置流每次发射都重建背景/查字体是浪费，没变就跳过
    private var appliedBackgroundAlpha: Float? = null
    private var appliedStyle: DesktopLyricStyle? = null
    private var appliedAlign: DesktopLyricAlign? = null
    private var appliedFontSizeSp: Float? = null
    private var appliedTheme: ThemeSettings? = null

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
        buildOverlayViews()
        observeState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_LOCK -> {
                // 通知文案/把手显隐由 settings 收集器统一同步（设置页改锁也走同一条）
                DesktopLyricStore.update(this) { it.copy(locked = !it.locked) }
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
        // 先停收集/节拍，避免销毁途中 render 又把窗口挂回来；两窗都摘干净
        stopping = true
        Choreographer.getInstance().removeFrameCallback(dragFrameCallback)
        scope.cancel()
        detachLyric()
        detachHandle()
        lyricView = null
        handleView = null
        currentLineView = null
        nextLineView = null
        lyricParams = null
        handleParams = null
        DesktopLyricStore.setRunning(false)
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
                val lockChanged = s.locked != style.locked
                style = s
                theme = t
                applyStyle()
                // 不管锁定从哪改（把手/通知/设置页），通知上的解锁入口文案都跟上
                if (lockChanged) notifyForeground()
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
        // 逐字上色节拍：只在播放中 20fps 外推（同行只换 span 颜色+
        // invalidate，见 renderWordedLine）。事件驱动：暂停/无歌时
        // 节拍协程整体停掉，不再 50ms 空转醒来（服务常驻时尤其耗电）
        scope.launch {
            var tickJob: kotlinx.coroutines.Job? = null
            player.state.map { it.isPlaying }.distinctUntilChanged().collect { playing ->
                tickJob?.cancel()
                tickJob = if (playing) {
                    launch {
                        while (true) {
                            delay(TICK_MS)
                            if (lyricAttached) render()
                        }
                    }
                } else {
                    null
                }
            }
        }
    }

    private fun currentPositionMs(): Long {
        if (!playback.isPlaying) return basePositionMs
        val elapsed = SystemClock.elapsedRealtime() - baseElapsedMs
        return basePositionMs + (elapsed * playback.speed).toLong()
    }

    // ---- 悬浮窗 View ----

    private fun dp(value: Float): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun buildOverlayViews() {
        // 歌词窗宽度贴合文本：WRAP_CONTENT + 文本 maxWidth 封顶（长行在
        // 屏宽内换行），不再占近整屏宽的透明区。gravity 水平居中 + x 为
        // 相对屏幕中心的偏移：行宽变化时窗口向两侧对称伸缩，中心不动、不跳。
        val maxTextWidth = resources.displayMetrics.widthPixels - dp(48f)
        fun lyricLine(): TextView = TextView(this).apply {
            gravity = Gravity.CENTER
            maxWidth = maxTextWidth
            // 下一行即使为空也保留一行高（见 render），行数变化不改窗高
            minLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        val current = lyricLine()
        val next = lyricLine()
        val lyric = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12f), dp(6f), dp(12f), dp(8f))
            addView(current)
            addView(next)
            // 不挂任何触摸监听：穿透靠窗口 flag，不靠 View 不消费
        }
        currentLineView = current
        nextLineView = next
        lyricView = lyric
        lyricParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            lyricFlags(),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = if (style.windowCenterOffsetX == DesktopLyricSettings.UNSET_POSITION) {
                0
            } else {
                style.windowCenterOffsetX
            }
            y = if (style.windowY >= 0) style.windowY else dp(DEFAULT_Y_DP)
        }

        // 把手窗：唯一可交互的小窗（约 36dp 高的半透明胶囊），居中悬在
        // 歌词上方。左侧拖动区移动两窗，右侧「锁定」点按锁定；锁定后
        // 整窗摘掉（syncWindows），不留任何可触摸区域。
        val grip = handleLabel("≡ 拖动").apply {
            contentDescription = "拖动桌面歌词"
            setOnTouchListener { _, event -> onDragTouch(event) }
        }
        val lockButton = handleLabel("锁定").apply {
            contentDescription = "锁定桌面歌词，锁定后触摸穿透"
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.argb(80, 255, 255, 255))
            }
            setOnClickListener {
                DesktopLyricStore.update(this@DesktopLyricService) {
                    it.copy(locked = true)
                }
            }
        }
        val handle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.argb(150, 0, 0, 0))
            }
            addView(grip)
            addView(lockButton)
        }
        handleView = handle
        handleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            handleFlags(),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }
        clampLyricPosition()
        positionHandle()
        applyStyle()
    }

    private fun handleLabel(text: String): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.WHITE)
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

    @Suppress("DEPRECATION")
    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            // API 24/25 没有 TYPE_APPLICATION_OVERLAY，旧类型在有权限时仍可用
            WindowManager.LayoutParams.TYPE_PHONE
        }

    /**
     * 歌词窗 flags：恒 FLAG_NOT_TOUCHABLE（锁定与否都穿透，触摸直达
     * 底下 App）+ 不抢焦点。锁定与未锁定的区别只在把手窗挂不挂，
     * 歌词窗本身永不参与触摸分发。
     */
    private fun lyricFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

    /** 把手窗 flags：唯一可触摸的窗；不带 NOT_TOUCHABLE，其余同歌词窗。 */
    private fun handleFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

    private fun applyStyle() {
        val lyric = lyricView ?: return
        if (appliedBackgroundAlpha != style.backgroundAlpha ||
            appliedStyle != style.style
        ) {
            appliedBackgroundAlpha = style.backgroundAlpha
            appliedStyle = style.style
            // 版式真生效：极简无底（透明度设置不参与）、卡片大圆角+描边+
            // 大内边距、双行/单行常规半透明底。触摸模型不变：歌词窗恒穿透。
            lyric.background = when (style.style) {
                DesktopLyricStyle.MINIMAL -> null
                DesktopLyricStyle.CARD -> GradientDrawable().apply {
                    cornerRadius = 24f * resources.displayMetrics.density
                    setColor(
                        Color.argb(
                            (style.backgroundAlpha * 255).toInt().coerceIn(0, 255),
                            0,
                            0,
                            0,
                        ),
                    )
                    setStroke(dp(1f), Color.argb(90, 255, 255, 255))
                }
                DesktopLyricStyle.DOUBLE, DesktopLyricStyle.SINGLE ->
                    GradientDrawable().apply {
                        cornerRadius = 16f * resources.displayMetrics.density
                        setColor(
                            Color.argb(
                                (style.backgroundAlpha * 255).toInt().coerceIn(0, 255),
                                0,
                                0,
                                0,
                            ),
                        )
                    }
            }
            if (style.style == DesktopLyricStyle.CARD) {
                lyric.setPadding(dp(18f), dp(12f), dp(18f), dp(14f))
            } else {
                lyric.setPadding(dp(12f), dp(6f), dp(12f), dp(8f))
            }
            // 极简无底靠阴影保可读性，阴影加重；有底时恢复常规阴影
            val shadow = if (style.style == DesktopLyricStyle.MINIMAL) 8f else 4f
            currentLineView?.setShadowLayer(shadow, 0f, 1f, Color.BLACK)
            nextLineView?.setShadowLayer(shadow, 0f, 1f, Color.BLACK)
        }
        if (appliedAlign != style.align) {
            appliedAlign = style.align
            val start = style.align == DesktopLyricAlign.LEFT
            lyric.gravity = if (start) Gravity.START else Gravity.CENTER_HORIZONTAL
            currentLineView?.gravity = if (start) Gravity.START else Gravity.CENTER
            nextLineView?.gravity = if (start) Gravity.START else Gravity.CENTER
        }
        if (appliedFontSizeSp != style.fontSizeSp || appliedTheme != theme) {
            appliedFontSizeSp = style.fontSizeSp
            appliedTheme = theme
            currentLineView?.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, style.fontSizeSp)
                typeface = theme.lyricTypeface(this@DesktopLyricService, bold = true)
            }
            nextLineView?.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, style.fontSizeSp * 0.82f)
                typeface = theme.lyricTypeface(this@DesktopLyricService, bold = false)
            }
        }
        val params = lyricParams ?: return
        val oldX = params.x
        val oldY = params.y
        if (style.windowCenterOffsetX == DesktopLyricSettings.UNSET_POSITION ||
            style.windowY < 0
        ) {
            // 设置页「重置位置」（或从未拖过）：回默认居中位置，不用重启悬浮窗
            params.x = 0
            params.y = dp(DEFAULT_Y_DP)
        }
        clampLyricPosition()
        // 锁定切换只增删把手窗；位置变了才 updateViewLayout，
        // 字号/颜色变化靠 WRAP_CONTENT 自行 relayout，不必手动更新
        syncWindows()
        if (lyricAttached && (params.x != oldX || params.y != oldY)) {
            updateLayout(lyric, params)
        }
    }

    /**
     * 把歌词窗位置钳在屏内：x 是相对屏幕中心的偏移，留出把手可抓的
     * 边距；y 下限给把手留位（把手在歌词上方，歌词贴顶会把把手挤出屏）。
     * 返回位置是否被改动。旋转/分辨率变化后由 syncWindows 兜底调用。
     */
    private fun clampLyricPosition(): Boolean {
        val params = lyricParams ?: return false
        val metrics = resources.displayMetrics
        val maxOffsetX = (metrics.widthPixels / 2 - dp(40f)).coerceAtLeast(0)
        val clampedX = params.x.coerceIn(-maxOffsetX, maxOffsetX)
        val clampedY = params.y.coerceIn(
            dp(HANDLE_RESERVE_DP),
            (metrics.heightPixels - dp(80f)).coerceAtLeast(dp(HANDLE_RESERVE_DP)),
        )
        val changed = clampedX != params.x || clampedY != params.y
        params.x = clampedX
        params.y = clampedY
        return changed
    }

    /** 把手跟随歌词：同中心偏移，悬在歌词上方。返回把手位置是否变化。 */
    private fun positionHandle(): Boolean {
        val lyric = lyricParams ?: return false
        val handle = handleParams ?: return false
        val newY = (lyric.y - dp(HANDLE_RESERVE_DP)).coerceAtLeast(0)
        val changed = handle.x != lyric.x || handle.y != newY
        handle.x = lyric.x
        handle.y = newY
        return changed
    }

    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragStartWindowX = 0
    private var dragStartWindowY = 0

    // 拖动待应用位置：MOVE 只记最新坐标并预约一帧，帧回调里统一
    // updateViewLayout 两窗。输入事件率（可达 120Hz+）再高也至多
    // 每显示帧一次 WindowManager IPC，跟手 1:1 且不排队积压掉帧。
    private var pendingDragX = 0
    private var pendingDragY = 0
    private var dragFramePosted = false
    private val dragFrameCallback = Choreographer.FrameCallback {
        dragFramePosted = false
        if (!stopping) applyDragPosition()
    }

    private fun applyDragPosition() {
        val params = lyricParams ?: return
        params.x = pendingDragX
        params.y = pendingDragY
        clampLyricPosition()
        positionHandle()
        lyricView?.let { if (lyricAttached) updateLayout(it, params) }
        val handle = handleView
        val hParams = handleParams
        if (handle != null && hParams != null && handleAttached) {
            updateLayout(handle, hParams)
        }
    }

    /** 只有把手的拖动区进这里；歌词窗 NOT_TOUCHABLE，永远收不到触摸。 */
    private fun onDragTouch(event: MotionEvent): Boolean {
        if (style.locked || stopping) return false
        val params = lyricParams ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartRawX = event.rawX
                dragStartRawY = event.rawY
                dragStartWindowX = params.x
                dragStartWindowY = params.y
                pendingDragX = params.x
                pendingDragY = params.y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                pendingDragX =
                    dragStartWindowX + (event.rawX - dragStartRawX).toInt()
                pendingDragY =
                    dragStartWindowY + (event.rawY - dragStartRawY).toInt()
                if (!dragFramePosted) {
                    dragFramePosted = true
                    Choreographer.getInstance()
                        .postFrameCallback(dragFrameCallback)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 松手先把最后一帧位置同步落窗，再落盘，不丢尾巴
                if (dragFramePosted) {
                    Choreographer.getInstance()
                        .removeFrameCallback(dragFrameCallback)
                    dragFramePosted = false
                }
                applyDragPosition()
                DesktopLyricStore.update(this) {
                    it.copy(
                        windowCenterOffsetX = params.x,
                        windowY = params.y,
                    )
                }
                return true
            }
        }
        return false
    }

    /**
     * 双窗挂载状态的唯一出口：无曲两窗都摘；有曲挂歌词窗，未锁定再挂
     * 把手窗，锁定摘把手（全穿透）。render 每帧调用也无妨——已挂的窗
     * 只在位置被钳动时才 updateViewLayout，不逐帧打 WindowManager。
     */
    private fun syncWindows() {
        if (stopping || !hasSong) {
            detachLyric()
            detachHandle()
            return
        }
        val lyric = lyricView ?: return
        val params = lyricParams ?: return
        if (clampLyricPosition() && lyricAttached) updateLayout(lyric, params)
        if (!lyricAttached && !attach(lyric, params)) {
            onAttachFailed()
            return
        }
        lyricAttached = true
        if (style.locked) {
            detachHandle()
            return
        }
        val handle = handleView ?: return
        val hParams = handleParams ?: return
        val moved = positionHandle()
        if (!handleAttached) {
            if (!attach(handle, hParams)) {
                onAttachFailed()
                return
            }
            handleAttached = true
        } else if (moved) {
            updateLayout(handle, hParams)
        }
    }

    private fun attach(
        view: View,
        params: WindowManager.LayoutParams,
    ): Boolean = try {
        windowManager.addView(view, params)
        true
    } catch (e: Exception) {
        false
    }

    private fun onAttachFailed() {
        // 权限被收回等：如实关掉期望状态，不留「开着但没窗」的假状态；
        // stopping 防 render 在销毁前反复重试 addView
        stopping = true
        detachLyric()
        detachHandle()
        DesktopLyricStore.update(this) { it.copy(enabled = false) }
        stopSelf()
    }

    private fun detachLyric() {
        if (!lyricAttached) return
        lyricView?.let { runCatching { windowManager.removeView(it) } }
        lyricAttached = false
    }

    private fun detachHandle() {
        if (!handleAttached) return
        handleView?.let { runCatching { windowManager.removeView(it) } }
        handleAttached = false
    }

    private fun updateLayout(view: View, params: WindowManager.LayoutParams) {
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    // ---- 渲染 ----

    private fun render() {
        val song = playback.currentSong
        if (song == null) {
            // 无当前曲：两窗都摘（不挡桌面），Service/通知保留等下一首
            hasSong = false
            syncWindows()
            return
        }
        hasSong = true
        syncWindows()
        if (stopping) return
        val currentView = currentLineView ?: return
        val nextView = nextLineView ?: return
        val dimAlpha = if (playback.isPlaying) 1f else 0.84f
        if (currentView.alpha != dimAlpha) currentView.alpha = dimAlpha
        if (nextView.alpha != dimAlpha) nextView.alpha = dimAlpha

        // 快照与当前曲对不上（切歌瞬间歌词还没跟上）：只显示歌名，不串旧歌词
        val lyric = if (snapshot.songKey == songKey(song)) {
            snapshot.lyric
        } else {
            null
        }
        val lines = lyric?.lines.orEmpty()
        if (lines.isEmpty()) {
            clearWordedCache()
            setTextIfChanged(currentView, song.title)
            currentView.setTextColor(style.highlightArgb)
            setTextIfChanged(
                nextView,
                when {
                    snapshot.failed && snapshot.songKey == songKey(song) ->
                        LyricMessages.LOAD_FAILED
                    snapshot.loading || lyric == null -> "歌词加载中…"
                    else -> "暂无歌词"
                },
            )
            nextView.setTextColor(withAlpha(style.textArgb, 0.75f))
            // 无歌词时第二行是状态说明（加载中/暂无），单行版式也保留
            nextView.visibility = View.VISIBLE
            return
        }

        val position = currentPositionMs()
        val activeIndex = lines.indexOfLast { it.timeMs <= position }
        val currentLine = lines.getOrNull(activeIndex)
        val nextLine = lines.getOrNull(activeIndex + 1)

        if (currentLine == null) {
            // 前奏：第一行弱显预告，下一行给第二行
            clearWordedCache()
            setTextIfChanged(currentView, lines.first().text)
            currentView.setTextColor(withAlpha(style.textArgb, 0.65f))
            setTextIfChanged(nextView, lines.getOrNull(1)?.text.orEmpty())
            nextView.visibility = secondLineVisibility()
        } else if (currentLine.words.isEmpty()) {
            // 无逐字时间整行高亮：换行才 setText（setTextIfChanged 守卫）
            clearWordedCache()
            setTextIfChanged(currentView, currentLine.text)
            currentView.setTextColor(style.highlightArgb)
            setTextIfChanged(nextView, secondLineText(currentLine, nextLine))
        } else {
            renderWordedLine(currentView, currentLine, position)
            setTextIfChanged(nextView, secondLineText(currentLine, nextLine))
        }
        nextView.setTextColor(withAlpha(style.textArgb, 0.75f))
        // 双行/极简/卡片：第二行恒 VISIBLE + minLines=1，最后一行无
        // 下一行时也保留一行高，窗高不塌、当前行不跳。
        // 单行版式是用户明确选的矮窗，第二行 GONE（切版式时变一次高）。
        nextView.visibility = secondLineVisibility()
    }

    private fun secondLineVisibility(): Int =
        if (style.style == DesktopLyricStyle.SINGLE) View.GONE else View.VISIBLE

    /**
     * 第二行内容：译文/罗马音优先且当前行有对应文本时显示它，否则下一行。
     * 歌词显示总开关（译文/罗马音）关掉时同样回退下一行，与播放页同步。
     */
    private fun secondLineText(
        current: com.yieyu.core.domain.model.LyricLine,
        next: com.yieyu.core.domain.model.LyricLine?,
    ): String = when {
        style.secondLine == DesktopLyricSecondLine.TRANSLATION &&
            theme.lyricTranslationEnabled ->
            current.translation?.takeIf { it.isNotBlank() } ?: next?.text.orEmpty()
        style.secondLine == DesktopLyricSecondLine.ROMA &&
            theme.lyricRomaEnabled ->
            current.roma?.takeIf { it.isNotBlank() } ?: next?.text.orEmpty()
        else -> next?.text.orEmpty()
    }

    /** 文本没变就不 setText，避免逐帧 relayout 让 WRAP_CONTENT 窗口抖动 */
    private fun setTextIfChanged(view: TextView, text: CharSequence) {
        if (view.text?.toString() != text.toString()) view.text = text
    }

    /**
     * 逐字高亮（节流版）：换行时才构建 Spannable 并 setText 一次
     * （这也是唯一可能改窗口尺寸的时刻）；同行逐帧只把颜色变了的
     * 字符 span 原地替换 + invalidate 重绘小窗，不 setText、
     * 不 relayout、不 updateViewLayout。进度量化到 1/16 步，
     * 颜色没变的帧连 invalidate 都省。暂停时位置冻结，颜色全不变，
     * 渲染近乎零成本。
     */
    private fun renderWordedLine(
        view: TextView,
        line: com.yieyu.core.domain.model.LyricLine,
        positionMs: Long,
    ) {
        val key = "${snapshot.songKey}|${line.timeMs}|${line.text}"
        val cached = wordedSpannable
        if (wordedLineKey != key || cached == null || view.text !== cached) {
            buildWordedLine(view, line, positionMs)
            wordedLineKey = key
            return
        }
        var dirty = false
        graphemeColors(line, positionMs).forEachIndexed { ordinal, color ->
            if (ordinal < wordedSpanColors.size &&
                wordedSpanColors[ordinal] != color
            ) {
                val old = wordedSpans[ordinal]
                val start = cached.getSpanStart(old)
                val spanEnd = cached.getSpanEnd(old)
                val replacement = ForegroundColorSpan(color)
                cached.removeSpan(old)
                cached.setSpan(
                    replacement,
                    start,
                    spanEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                wordedSpans[ordinal] = replacement
                wordedSpanColors[ordinal] = color
                dirty = true
            }
        }
        if (dirty) view.invalidate()
    }

    private fun buildWordedLine(
        view: TextView,
        line: com.yieyu.core.domain.model.LyricLine,
        positionMs: Long,
    ) {
        val builder = StringBuilder()
        val ranges = mutableListOf<Pair<Int, Int>>()
        // span 按字形簇切分（代理对/ZWJ/国旗不切碎），与三面同口径
        line.words.forEach { word ->
            lyricGraphemes(word.text).forEach { grapheme ->
                val start = builder.length
                builder.append(grapheme.text)
                ranges += start to builder.length
            }
        }
        val colors = graphemeColors(line, positionMs)
        val spannable = SpannableString(builder.toString())
        wordedSpans.clear()
        wordedSpanColors.clear()
        ranges.forEachIndexed { i, (start, end) ->
            val span = ForegroundColorSpan(colors[i])
            spannable.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            wordedSpans += span
            wordedSpanColors += colors[i]
        }
        wordedSpannable = spannable
        // BufferType.NORMAL 对 Spanned 原样持有引用，后续原地换 span 才有效
        view.text = spannable
    }

    /**
     * 每字形簇颜色（与 span 顺序一致）：已唱边界按词进度在
     * 字形坐标上移动，覆盖率走 domain 羽化纯数学（等宽口径，
     * 同迷你条），羽化宽度读 LyricEffects 唯一派生；颜色仍是
     * 桌面歌词独立存储的 style 两色，不被主题逐字色覆盖。
     * 量化 1/16 步：颜色没跨步的帧不重绘（节流口径不变）。
     */
    private fun graphemeColors(
        line: com.yieyu.core.domain.model.LyricLine,
        positionMs: Long,
    ): List<Int> {
        val featherFraction = theme.lyricEffects().featherFraction
        return buildList {
            line.words.forEachIndexed { index, word ->
                val end = LyricTiming.wordEndMs(
                    startMs = word.startMs,
                    durationMs = word.durationMs,
                    nextStartMs = line.words.getOrNull(index + 1)?.startMs,
                )
                val progress =
                    LyricTiming.wordProgress(positionMs, word.startMs, end)
                val graphemes = lyricGraphemes(word.text)
                graphemes.forEachIndexed { graphemeIndex, _ ->
                    val factor = lyricFeatherFactor(
                        startPx = graphemeIndex.toFloat(),
                        widthPx = 1f,
                        boundaryPx = progress * graphemes.size,
                        halfWidthPx = lyricFeatherHalfWidthPx(
                            fontSizePx = 1f,
                            featherFraction = featherFraction,
                            indexInWord = graphemeIndex,
                            graphemeCount = graphemes.size,
                        ),
                    )
                    val quantized = (factor.coerceIn(0f, 1f) * 16f).toInt() / 16f
                    add(lerpColor(style.textArgb, style.highlightArgb, quantized))
                }
            }
        }
    }

    private fun clearWordedCache() {
        wordedLineKey = null
        wordedSpannable = null
        wordedSpans.clear()
        wordedSpanColors.clear()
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
                    "已锁定（全穿透），点「解锁」恢复把手；设置里也能解锁"
                } else {
                    "歌词区域触摸穿透；拖动小把手移动，点「锁定」隐藏把手"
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
        private const val DEFAULT_Y_DP = 120f

        /** 把手高（约 36dp）+ 与歌词的间距：把手占位与歌词 y 下限共用 */
        private const val HANDLE_RESERVE_DP = 44f
    }
}
