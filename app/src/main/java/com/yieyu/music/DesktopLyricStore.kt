package com.yieyu.music

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 桌面歌词的样式与开关（持久化）。
 *
 * 与 ThemeSettings 分开存：悬浮窗样式（字号/颜色/底透明度/位置/锁定）
 * 只服务桌面歌词，不进主题 schema；字体族则复用主题的歌词字体设置，
 * 两边一致。位置存像素：横向是相对屏幕中心的偏移（窗口水平居中
 * gravity，行宽变化时中心不动），纵向是距顶距离。
 */
/** 桌面歌词版式：每种都在悬浮窗上真实改变行数/底/边框，不是换个名字 */
enum class DesktopLyricStyle(val label: String) {
    /** 当前行 + 下一行，半透明底（原有版式） */
    DOUBLE("双行"),
    /** 只显示当前行，窗更矮、更不挡画面 */
    SINGLE("单行"),
    /** 无底色，只靠文字阴影，背景透明度设置不参与 */
    MINIMAL("极简无底"),
    /** 大圆角卡片 + 描边 + 更大内边距 */
    CARD("卡片"),
    ;

    companion object {
        fun fromName(name: String?): DesktopLyricStyle =
            entries.firstOrNull { it.name == name } ?: DOUBLE
    }
}

enum class DesktopLyricAlign(val label: String) {
    CENTER("居中"),
    LEFT("左对齐"),
    ;

    companion object {
        fun fromName(name: String?): DesktopLyricAlign =
            entries.firstOrNull { it.name == name } ?: CENTER
    }
}

/**
 * 第二行显示什么：下一行预告，或当前行译文/罗马音（无则回退下一行）。
 * 译文/罗马音还受歌词显示总开关管辖（ThemeSettings），关掉时回退下一行，
 * 与播放页一致，不在桌面歌词单独开后门。
 */
enum class DesktopLyricSecondLine(val label: String) {
    NEXT("下一行"),
    TRANSLATION("译文优先"),
    ROMA("罗马音优先"),
    ;

    companion object {
        fun fromName(name: String?): DesktopLyricSecondLine =
            entries.firstOrNull { it.name == name } ?: NEXT
    }
}

data class DesktopLyricSettings(
    /** 用户期望状态：开 = 应有悬浮窗（权限被收回/进程被杀时与实际运行状态可能不一致） */
    val enabled: Boolean = false,
    val fontSizeSp: Float = DEFAULT_FONT_SIZE_SP,
    /** 当前行已唱部分颜色 ARGB */
    val highlightArgb: Int = DEFAULT_HIGHLIGHT_ARGB,
    /** 未唱部分 / 下一行颜色 ARGB */
    val textArgb: Int = DEFAULT_TEXT_ARGB,
    /** 悬浮窗底色（黑）不透明度 0..0.9 */
    val backgroundAlpha: Float = DEFAULT_BG_ALPHA,
    /**
     * 锁定 = 摘掉拖动把手窗、全触摸穿透，只能从通知栏/设置解锁。
     * 歌词窗本身无论锁定与否都穿透（FLAG_NOT_TOUCHABLE），锁定只管把手。
     * 持久化：重启后保持锁定，不会突然冒出把手挡操作。
     */
    val locked: Boolean = false,
    /** 相对屏幕中心的横向偏移 px；[UNSET_POSITION] = 未拖过/已重置，居中 */
    val windowCenterOffsetX: Int = UNSET_POSITION,
    /** 距屏幕顶部 px；-1 = 未拖过/已重置，用默认位置 */
    val windowY: Int = -1,
    val style: DesktopLyricStyle = DesktopLyricStyle.DOUBLE,
    val align: DesktopLyricAlign = DesktopLyricAlign.CENTER,
    val secondLine: DesktopLyricSecondLine = DesktopLyricSecondLine.NEXT,
) {
    fun normalized(): DesktopLyricSettings = copy(
        fontSizeSp = fontSizeSp.finiteOr(DEFAULT_FONT_SIZE_SP)
            .coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP),
        highlightArgb = highlightArgb or ALPHA_OPAQUE,
        textArgb = textArgb or ALPHA_OPAQUE,
        backgroundAlpha = backgroundAlpha.finiteOr(DEFAULT_BG_ALPHA)
            .coerceIn(0f, MAX_BG_ALPHA),
        windowY = if (windowY < -1) -1 else windowY,
    )

    companion object {
        const val DEFAULT_FONT_SIZE_SP = 18f
        const val MIN_FONT_SIZE_SP = 13f
        const val MAX_FONT_SIZE_SP = 30f
        const val DEFAULT_BG_ALPHA = 0.45f
        const val MAX_BG_ALPHA = 0.9f
        const val DEFAULT_HIGHLIGHT_ARGB: Int = 0xFFFFD54F.toInt()
        const val DEFAULT_TEXT_ARGB: Int = 0xFFFFFFFF.toInt()
        private const val ALPHA_OPAQUE: Int = 0xFF000000.toInt()

        /** 横向偏移的「未设置」哨兵（偏移本身可正可负，不能用 -1） */
        const val UNSET_POSITION: Int = Int.MIN_VALUE

        /** 桌面歌词文字色快捷色板（只是取色快捷方式） */
        val COLOR_SWATCHES: List<Int> = listOf(
            0xFFFFFFFF.toInt(),
            0xFFFFD54F.toInt(),
            0xFF8ECAE6.toInt(),
            0xFFA7F3D0.toInt(),
            0xFFFFB4A2.toInt(),
            0xFFD8B4FE.toInt(),
            0xFF212121.toInt(),
        )
    }
}

private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback

/**
 * 桌面歌词设置的单例存储：设置页改、悬浮窗 Service 读同一条 [StateFlow]，
 * 改样式即时生效不用重启 Service。首次使用时 [init] 读盘（小文件同步读）。
 */
object DesktopLyricStore {

    private const val PREFS_NAME = "yieyu_desktop_lyric"

    private val _settings = MutableStateFlow(DesktopLyricSettings())
    val settings: StateFlow<DesktopLyricSettings> = _settings.asStateFlow()

    /** Service 实际运行状态（与 settings.enabled 的期望状态分开，界面据此如实提示） */
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val p = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            _settings.value = DesktopLyricSettings(
                enabled = p.getBoolean("enabled", false),
                fontSizeSp = p.getFloat(
                    "fontSizeSp",
                    DesktopLyricSettings.DEFAULT_FONT_SIZE_SP,
                ),
                highlightArgb = p.getInt(
                    "highlightArgb",
                    DesktopLyricSettings.DEFAULT_HIGHLIGHT_ARGB,
                ),
                textArgb = p.getInt("textArgb", DesktopLyricSettings.DEFAULT_TEXT_ARGB),
                backgroundAlpha = p.getFloat(
                    "backgroundAlpha",
                    DesktopLyricSettings.DEFAULT_BG_ALPHA,
                ),
                locked = p.getBoolean("locked", false),
                // 旧 windowX 是左上角绝对坐标，与中心偏移语义不同，不迁移：
                // 升级后位置回默认居中一次，拖一次即按新语义落盘
                windowCenterOffsetX = p.getInt(
                    "windowCenterOffsetX",
                    DesktopLyricSettings.UNSET_POSITION,
                ),
                windowY = p.getInt("windowY", -1),
                style = DesktopLyricStyle.fromName(p.getString("style", null)),
                align = DesktopLyricAlign.fromName(p.getString("align", null)),
                secondLine = DesktopLyricSecondLine.fromName(
                    p.getString("secondLine", null),
                ),
            ).normalized()
        }
    }

    // 同 AppPrefs：拖动位置（Service）与设置页/备份恢复并发改，串行化防旧快照覆盖落盘
    @Synchronized
    fun update(context: Context, transform: (DesktopLyricSettings) -> DesktopLyricSettings) {
        init(context)
        _settings.update { transform(it).normalized() }
        val s = _settings.value
        prefs?.edit()
            ?.putBoolean("enabled", s.enabled)
            ?.putFloat("fontSizeSp", s.fontSizeSp)
            ?.putInt("highlightArgb", s.highlightArgb)
            ?.putInt("textArgb", s.textArgb)
            ?.putFloat("backgroundAlpha", s.backgroundAlpha)
            ?.putBoolean("locked", s.locked)
            ?.putInt("windowCenterOffsetX", s.windowCenterOffsetX)
            ?.putInt("windowY", s.windowY)
            ?.putString("style", s.style.name)
            ?.putString("align", s.align.name)
            ?.putString("secondLine", s.secondLine.name)
            ?.apply()
    }

    internal fun setRunning(running: Boolean) {
        _running.value = running
    }
}

/** 悬浮窗权限（SYSTEM_ALERT_WINDOW）检查与系统设置引导 */
object DesktopLyricPermission {

    fun canDrawOverlays(context: Context): Boolean =
        Settings.canDrawOverlays(context)

    /**
     * 跳系统「显示在其他应用上层」设置页（带包名直达本应用那一页）。
     * 个别 ROM 不认包名 Uri 会抛异常，兜底跳不带包名的列表页。
     */
    fun openOverlaySettings(context: Context) {
        val withPackage = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(withPackage)
        } catch (e: Exception) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}

/** 桌面歌词 Service 的启停入口（设置页 / 通知栏共用） */
object DesktopLyricController {

    /**
     * 打开桌面歌词。没悬浮窗权限时不启动、返回 false，由调用方引导授权——
     * 强行 start 只会让 Service 挂着却加不上窗口，界面还以为开了。
     * 后台冷启动恢复时 startForegroundService 会被系统拒绝
     * （ForegroundServiceStartNotAllowedException）：捕获降级返回 false，
     * enabled 意图保留，用户回前台进设置页再启，不崩进程。
     */
    fun start(context: Context): Boolean {
        DesktopLyricStore.init(context)
        if (!DesktopLyricPermission.canDrawOverlays(context)) return false
        DesktopLyricStore.update(context) { it.copy(enabled = true) }
        return runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DesktopLyricService::class.java),
            )
        }.isSuccess
    }

    fun stop(context: Context) {
        DesktopLyricStore.init(context)
        DesktopLyricStore.update(context) { it.copy(enabled = false) }
        context.stopService(Intent(context, DesktopLyricService::class.java))
    }
}
