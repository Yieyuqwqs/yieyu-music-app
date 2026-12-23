package com.yieyu.music

import android.content.Context
import android.content.SharedPreferences
import com.yieyu.core.domain.model.FavoriteSortMode
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.ui.AppLanguage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 底栏样式：透明悬浮（默认，导航与迷你播放条都真透明）/ 实色贴底 */
enum class BottomBarStyle(val label: String) {
    GLASS("透明悬浮"),
    SOLID("实色贴底"),
    ;

    companion object {
        fun fromName(name: String?): BottomBarStyle =
            entries.firstOrNull { it.name == name } ?: GLASS
    }
}

/** 应用级杂项设置（语言 / 界面与手势 / 歌词推送 / 缓存上限 / 解析优先级 /本地音乐过滤）。 */
data class AppPrefsState(
    val language: AppLanguage = AppLanguage.ZH,
    val bottomBarStyle: BottomBarStyle = BottomBarStyle.GLASS,
    /** 底栏是否显示文字标签（关 = 只剩图标） */
    val bottomBarLabels: Boolean = true,
    /** 迷你播放器是否悬浮显示（关掉后进播放页走通知/队列等其它入口） */
    val miniPlayerEnabled: Boolean = true,
    /** 设置子页按返回：true 先回设置列表，false 直接退出设置页 */
    val settingsBackToList: Boolean = true,
    /** 重按当前 Tab 是否弹回该 Tab 根页面 */
    val retapTabToRoot: Boolean = true,
    /** Lyricon（词幕）歌词推送：需对方 App + LSPosed 模块，本机只负责推送 */
    val lyriconEnabled: Boolean = false,
    /** 音乐上岛：把整首 LRC 写进会话 metadata 的 lyricInfo，供 ColorOS 等系统读取 */
    val islandLyricEnabled: Boolean = false,
    /** 缓存上限 MB；0 = 不限。超限时按最旧优先淘汰（见 CacheManager.enforceLimit） */
    val cacheLimitMb: Int = 0,
    /** 解析通道顺序（全部通道都在列，顺序即尝试顺序） */
    val resolveOrder: List<ResolveChannel> = ResolveChannel.entries.toList(),
    /** 被用户关掉的通道（不在集合里 = 启用） */
    val resolveDisabled: Set<ResolveChannel> = emptySet(),
    /** 第三方解析总开关：关时网关/脚本不参与，个人账号直连不受影响 */
    val thirdPartyResolveEnabled: Boolean = true,
    /** 本地扫描过滤：最短时长（秒），短于它的音频（铃声/提示音等）不进列表 */
    val localMinDurationSec: Int = 0,
    /** 本地扫描过滤：只保留无损格式（flac/wav/ape/alac/dsd） */
    val localLosslessOnly: Boolean = false,
    /** 收藏排序方式（歌单页选，持久化，进备份） */
    val favoriteSortMode: FavoriteSortMode = FavoriteSortMode.RECENT_FIRST,
    /** 同步 QQ「我在听歌」状态：播 QQ 歌时上报，QQ 状态显示在听什么歌 */
    val qqListeningSyncEnabled: Boolean = true,
)

object AppPrefs {

    private var prefs: SharedPreferences? = null

    private val _state = MutableStateFlow(AppPrefsState())
    val state: StateFlow<AppPrefsState> = _state.asStateFlow()

    /** 幂等初始化：MusicApp 启动时调，界面层也可兜底调 */
    @Synchronized
    fun init(context: Context) {
        prefs?.let { _ -> return }
        val p = context.applicationContext
            .getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        prefs = p
        _state.value = AppPrefsState(
            language = AppLanguage.fromName(p.getString(KEY_LANGUAGE, null)),
            bottomBarStyle = BottomBarStyle.fromName(p.getString(KEY_BOTTOM_BAR_STYLE, null)),
            bottomBarLabels = p.getBoolean(KEY_BOTTOM_BAR_LABELS, true),
            miniPlayerEnabled = p.getBoolean(KEY_MINI_PLAYER, true),
            settingsBackToList = p.getBoolean(KEY_SETTINGS_BACK_TO_LIST, true),
            retapTabToRoot = p.getBoolean(KEY_RETAP_TAB, true),
            lyriconEnabled = p.getBoolean(KEY_LYRICON, false),
            islandLyricEnabled = p.getBoolean(KEY_ISLAND, false),
            cacheLimitMb = p.getInt(KEY_CACHE_LIMIT_MB, 0).coerceAtLeast(0),
            resolveOrder = ResolveChannel.parseOrder(p.getString(KEY_RESOLVE_ORDER, null)),
            resolveDisabled = p.getString(KEY_RESOLVE_DISABLED, null)
                .orEmpty().split(',')
                .mapNotNull { ResolveChannel.fromName(it.trim()) }
                .toSet(),
            thirdPartyResolveEnabled =
                p.getBoolean(KEY_THIRD_PARTY_RESOLVE, true),
            localMinDurationSec = p.getInt(KEY_LOCAL_MIN_SEC, 0).coerceAtLeast(0),
            localLosslessOnly = p.getBoolean(KEY_LOCAL_LOSSLESS_ONLY, false),
            favoriteSortMode = FavoriteSortMode.fromName(
                p.getString(KEY_FAVORITE_SORT, null),
            ),
            qqListeningSyncEnabled = p.getBoolean(KEY_QQ_LISTENING_SYNC, true),
        )
    }

    // 备份恢复在 IO 线程、设置页在主线程并发改：读-改-写-落盘必须串行，
    // 否则后写者拿旧快照整表覆盖，先改的那项静默丢失
    @Synchronized
    fun update(transform: (AppPrefsState) -> AppPrefsState) {
        val next = transform(_state.value)
        _state.value = next
        prefs?.edit()?.apply {
            putString(KEY_LANGUAGE, next.language.name)
            putString(KEY_BOTTOM_BAR_STYLE, next.bottomBarStyle.name)
            putBoolean(KEY_BOTTOM_BAR_LABELS, next.bottomBarLabels)
            putBoolean(KEY_MINI_PLAYER, next.miniPlayerEnabled)
            putBoolean(KEY_SETTINGS_BACK_TO_LIST, next.settingsBackToList)
            putBoolean(KEY_RETAP_TAB, next.retapTabToRoot)
            putBoolean(KEY_LYRICON, next.lyriconEnabled)
            putBoolean(KEY_ISLAND, next.islandLyricEnabled)
            putInt(KEY_CACHE_LIMIT_MB, next.cacheLimitMb)
            putString(KEY_RESOLVE_ORDER, next.resolveOrder.joinToString(",") { it.name })
            putString(KEY_RESOLVE_DISABLED, next.resolveDisabled.joinToString(",") { it.name })
            putBoolean(KEY_THIRD_PARTY_RESOLVE, next.thirdPartyResolveEnabled)
            putInt(KEY_LOCAL_MIN_SEC, next.localMinDurationSec)
            putBoolean(KEY_LOCAL_LOSSLESS_ONLY, next.localLosslessOnly)
            putString(KEY_FAVORITE_SORT, next.favoriteSortMode.name)
            putBoolean(KEY_QQ_LISTENING_SYNC, next.qqListeningSyncEnabled)
            apply()
        }
    }

    /** 解析链在非界面线程读顺序：直接读 prefs 原始值（不依赖 init 时机），保证设置页刚改完、
     * 下一首解析立刻按新顺序走。 */
    fun resolveChain(context: Context): ResolveChainConfig {
        val p = context.applicationContext
            .getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        val order = ResolveChannel.parseOrder(p.getString(KEY_RESOLVE_ORDER, null))
        val disabled = p.getString(KEY_RESOLVE_DISABLED, null)
            .orEmpty().split(',')
            .mapNotNull { ResolveChannel.fromName(it.trim()) }
            .toSet()
        return ResolveChainConfig(
            order = order,
            disabled = disabled,
            thirdPartyEnabled = p.getBoolean(KEY_THIRD_PARTY_RESOLVE, true),
        )
    }

    fun cacheLimitMb(context: Context): Int =
        context.applicationContext
            .getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .getInt(KEY_CACHE_LIMIT_MB, 0).coerceAtLeast(0)

    private const val KEY_LANGUAGE = "app_language"
    private const val KEY_BOTTOM_BAR_STYLE = "bottom_bar_style"
    private const val KEY_BOTTOM_BAR_LABELS = "bottom_bar_labels"
    private const val KEY_MINI_PLAYER = "mini_player_enabled"
    private const val KEY_SETTINGS_BACK_TO_LIST = "settings_back_to_list"
    private const val KEY_RETAP_TAB = "retap_tab_to_root"
    private const val KEY_LYRICON = "lyricon_enabled"
    private const val KEY_ISLAND = "island_lyric_enabled"
    private const val KEY_CACHE_LIMIT_MB = "cache_limit_mb"
    private const val KEY_RESOLVE_ORDER = "resolve_order"
    private const val KEY_RESOLVE_DISABLED = "resolve_disabled"
    private const val KEY_THIRD_PARTY_RESOLVE = "third_party_resolve_enabled"
    private const val KEY_LOCAL_MIN_SEC = "local_min_duration_sec"
    private const val KEY_LOCAL_LOSSLESS_ONLY = "local_lossless_only"
    private const val KEY_FAVORITE_SORT = "favorite_sort_mode"
    private const val KEY_QQ_LISTENING_SYNC = "qq_listening_sync_enabled"
}

/** 解析链配置快照（顺序/禁用/第三方总开关），组装层一次读齐。 */
data class ResolveChainConfig(
    val order: List<ResolveChannel>,
    val disabled: Set<ResolveChannel>,
    val thirdPartyEnabled: Boolean,
)
