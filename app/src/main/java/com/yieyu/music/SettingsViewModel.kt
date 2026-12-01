package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.PlaybackOptions
import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.network.config.RemoteConfigRepository
import com.yieyu.core.network.source.NeteaseApi
import com.yieyu.core.network.source.ResolveClient
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val baseUrl: String = "",
    val apiKey: String = "",
    val keyHeader: String = "X-API-KEY",
    val keyInQuery: Boolean = false,
    /** 是否允许明文 http（默认关；打开才放行自建无证书网关） */
    val allowCleartext: Boolean = false,
    val customized: Boolean = false,
    val platform: String = "",
    /** 卡密（服务端 authst）：IKUN 系 QQ/酷狗/酷我 取链必需，网易云不需要 */
    val authst: String = "",
    /** 当前平台是否要求卡密（决定输入框下方的提示文案） */
    val platformNeedsAuthst: Boolean = false,
    /** C/C++ 引擎自检结果（启动时跑一次） */
    val native: String = "",
    /** 热更新（远程配置）状态 */
    val remoteVersion: Int = 0,
    val remoteNote: String? = null,
    val remoteChecked: String = "从未",
    val remoteUrl: String = "",
    val favorites: Int = 0,
    /** 播放设置：失败自动跳过 / 音频焦点 / 启动自动播放 */
    val autoSkipOnError: Boolean = true,
    val shareAudioFocus: Boolean = true,
    val autoPlayOnStart: Boolean = false,
    /** 播放链接缓存条数 */
    val cachedUrls: Int = 0,
    val message: String? = null,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val remoteApi: RemoteApiSettings,
    private val sourceSettings: MusicSourceSettings,
    private val favorites: FavoriteRepository,
    private val history: SearchHistoryRepository,
    private val imageLoaderHolder: com.yieyu.core.ui.ImageLoaderHolder,
    private val resolver: ResolveClient,
    private val urlResolver: com.yieyu.core.player.playback.UrlResolver,
    private val playbackSettings: PlaybackSettings,
    private val netease: NeteaseApi,
    private val remoteConfig: RemoteConfigRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(load())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    private fun load() = SettingsUiState(
        baseUrl = remoteApi.baseUrl(),
        apiKey = remoteApi.apiKey(),
        authst = remoteApi.authst(),
        keyHeader = remoteApi.keyHeader(),
        keyInQuery = remoteApi.keyInQuery(),
        allowCleartext = remoteApi.allowCleartext(),
        customized = remoteApi.isCustomized(),
        platform = sourceSettings.platform().label,
        platformNeedsAuthst = sourceSettings.platform().requiresAuthst,
        native = NativeSelfCheck.lastStatus?.summary ?: "尚未自检",
        remoteVersion = remoteConfig.config.value.version,
        remoteNote = remoteConfig.config.value.note,
        remoteChecked = formatCheckedAt(remoteConfig.lastCheckedAt),
        remoteUrl = remoteConfig.url,
        favorites = favorites.favorites().size,
        autoSkipOnError = playbackSettings.options().autoSkipOnError,
        shareAudioFocus = playbackSettings.options().audioFocus == AudioFocusBehavior.PAUSE,
        autoPlayOnStart = playbackSettings.options().autoPlayOnStart,
        cachedUrls = runCatching { urlResolver.size() }.getOrDefault(0),
    )

    // ------------------------------------------------------------ 播放设置

    /** 三个开关都是**点了就生效**，不需要「应用」按钮：改开关本来就是要立刻感觉到 */
    fun onAutoSkipOnError(value: Boolean) {
        savePlaybackOptions(playbackSettings.options().copy(autoSkipOnError = value))
    }

    fun onShareAudioFocus(value: Boolean) {
        savePlaybackOptions(
            playbackSettings.options().copy(
                audioFocus = if (value) AudioFocusBehavior.PAUSE else AudioFocusBehavior.NONE,
            ),
        )
    }

    fun onAutoPlayOnStart(value: Boolean) {
        savePlaybackOptions(playbackSettings.options().copy(autoPlayOnStart = value))
    }

    private fun savePlaybackOptions(options: PlaybackOptions) {
        playbackSettings.update(options)
        _state.value = load().copy(message = "播放设置已更新")
    }

    /** 清空播放链接缓存：直链本来就不该长期留着（协议要求不超过 5 分钟） */
    fun clearUrlCache() {
        urlResolver.clearAll()
        _state.value = load().copy(message = "已清空播放链接缓存")
    }

    fun onBaseUrl(value: String) { _state.value = _state.value.copy(baseUrl = value) }
    fun onApiKey(value: String) { _state.value = _state.value.copy(apiKey = value) }
    fun onAuthst(value: String) { _state.value = _state.value.copy(authst = value) }
    fun onKeyHeader(value: String) { _state.value = _state.value.copy(keyHeader = value) }
    fun onKeyInQuery(value: Boolean) { _state.value = _state.value.copy(keyInQuery = value) }

    /** 明文 http 开关：改完立刻生效（OkHttp 每次请求都读一次设置） */
    fun onAllowCleartext(value: Boolean) {
        remoteApi.updateAllowCleartext(value)
        _state.value = _state.value.copy(allowCleartext = value)
    }

    fun save() {
        val snapshot = _state.value
        remoteApi.update(snapshot.baseUrl, snapshot.apiKey, snapshot.keyHeader, snapshot.keyInQuery)
        remoteApi.updateAuthst(snapshot.authst)
        _state.value = load().copy(message = "已保存并生效")
    }

    /**
     * 真机自检：跑一遍原生链路并导出报告到下载目录。
     *
     * 这台设备没有 adb/logcat，屏幕又能显示的字数有限，
     * 所以把完整证据落成文件，谁都能读（包括我自己）。
     */
    fun runDeviceReport(context: android.content.Context) {
        _state.value = _state.value.copy(message = "正在跑真机自检…")
        viewModelScope.launch {
            val result = runCatching { OnDeviceReport.run(context) }
            _state.value = _state.value.copy(
                message = result.fold(
                    onSuccess = { "报告已存到 $it" },
                    onFailure = { "自检失败：${it.message}" },
                ),
            )
        }
    }

    fun resetApi() {

        remoteApi.reset()
        _state.value = load().copy(message = "已恢复打包时的默认配置")
    }

    /**
     * 三层自检，逐层定位「放不了歌」断在哪：
     * 1. **搜索**：客户端直接打网易云公开接口（跟解析服务无关）
     * 2. **取链**：解析服务按 id 给直链
     * 3. **直链可播**：真去拉 1KB，确认那台 CDN 对本机可达且没防盗链
     *
     * 以前只测了 1 和 2，所以「取到地址但播不出声」这种情况完全看不出来。
     */
    fun testConnection() {
        // 先把输入框里的值落盘，这样「测试」测的就是屏幕上看到的东西
        val snapshot = _state.value
        remoteApi.update(snapshot.baseUrl, snapshot.apiKey, snapshot.keyHeader, snapshot.keyInQuery)
        remoteApi.updateAuthst(snapshot.authst)
        _state.value = load().copy(message = "正在三层自检…")
        viewModelScope.launch {
            // 1) 搜索
            val searched = runCatching { netease.search("夜航星", 1, 1).songs.firstOrNull() }
            val sample = searched.getOrNull()
            val searchText = if (sample != null) {
                "✓ 搜索（拿到样本 id=${sample.id}）"
            } else {
                "✗ 搜索：${searched.exceptionOrNull()?.message ?: "无结果"}"
            }

            // 2) 取链 + 3) 直链可播
            val chainText = if (sample == null) {
                "— 取链/直链：缺样本，跳过"
            } else {
                runCatching {
                    val resolved = resolver.resolve(MusicPlatform.NETEASE, sample.id, AudioQuality.HIGH)
                    val head = "✓ 取链（${resolved.quality.apiValue}${if (resolved.encrypted) "·加密" else ""}）"
                    "$head · ${resolver.probeStream(resolved.url)}"
                }.getOrElse { error ->
                    "✗ 取链：${error.message ?: "未知错误"}"
                }
            }

            _state.value = _state.value.copy(
                message = "$searchText · $chainText",
            )
        }
    }

    /**
     * 单独验证卡密：`POST /app/checkAuth`。
     *
     * 以前「API_KEY」既当网关密钥又当卡密发出去，用户根本无从判断自己填的对不对；
     * 现在卡密单独一格 + 单独一个验证按钮，错了当场就知道。
     */
    fun testAuthst() {
        val snapshot = _state.value
        remoteApi.update(snapshot.baseUrl, snapshot.apiKey, snapshot.keyHeader, snapshot.keyInQuery)
        remoteApi.updateAuthst(snapshot.authst)
        _state.value = _state.value.copy(message = "正在验证卡密…")
        viewModelScope.launch {
            val probe = resolver.checkAuthst(snapshot.authst)
            _state.value = _state.value.copy(message = probe.message)
        }
    }

    /** 手动拉一次远程配置（热更新） */
    fun refreshRemoteConfig() {
        viewModelScope.launch {
            _state.value = _state.value.copy(message = "正在拉取远程配置…")
            remoteConfig.refresh()
                .onSuccess { config -> _state.value = load().copy(message = "✓ 远程配置已更新（v${config.version}）") }
                .onFailure { error -> _state.value = load().copy(message = "✗ 拉取失败：${error.message ?: "未知错误"}") }
        }
    }

    private fun formatCheckedAt(at: Long): String {
        if (at <= 0L) return "从未"
        val minutes = ((System.currentTimeMillis() - at) / 60_000L).coerceAtLeast(0L)
        return when {
            minutes < 1 -> "刚刚"
            minutes < 60 -> "${minutes} 分钟前"
            else -> "${minutes / 60} 小时前"
        }
    }

    fun clearCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { imageLoaderHolder.clear() }
            history.clear()
            _state.value = _state.value.copy(message = "已清理图片缓存与搜索历史")
        }
    }

    fun consumeMessage() {
        _state.value = _state.value.copy(message = null)
    }
}
