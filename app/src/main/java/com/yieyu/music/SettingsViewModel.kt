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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 反馈消息的就近锚点：消息显示在触发它的那张卡片里，不只堆在页顶 */
enum class SettingsMessageAnchor {
    API, REPORT, PLAYBACK, URL_CACHE, REMOTE, CACHE,
}

data class SettingsUiState(
    val baseUrl: String = "",
    val apiKey: String = "",
    val keyHeader: String = "X-API-KEY",
    val keyInQuery: Boolean = false,
    /** 是否允许明文 http（默认关；打开才放行自建无证书网关） */
    val allowCleartext: Boolean = false,
    val customized: Boolean = false,
    val platform: String = "",
    /** 当前平台能力说明（可搜索/可播放等，与真实接入程度对齐） */
    val platformNote: String = "",
    /** C/C++ 引擎自检结果（启动时跑一次） */
    val native: String = "",
    /** 热更新（远程配置）状态 */
    val remoteVersion: Int = 0,
    val remoteNote: String? = null,
    val remoteChecked: String = "从未",
    val remoteUrl: String = "",
    /** 远程配置覆盖的解析地址（非空 = 设置页填的 BASE_URL 当前不生效） */
    val remoteOverrideBaseUrl: String? = null,
    /** 远程配置是否覆盖了 API_KEY（只报有无，不把密钥本身进 UI 状态） */
    val remoteOverrideApiKey: Boolean = false,
    val favorites: Int = 0,
    /** 播放设置：失败自动跳过 / 音频焦点 / 启动自动播放 */
    val autoSkipOnError: Boolean = true,
    val shareAudioFocus: Boolean = true,
    val autoPlayOnStart: Boolean = false,
    /** 播放链接缓存条数 */
    val cachedUrls: Int = 0,
    /** 异步动作进行中：对应按钮禁用防连点 */
    val testingConnection: Boolean = false,
    val runningReport: Boolean = false,
    val refreshingRemote: Boolean = false,
    val clearingCache: Boolean = false,
    val message: String? = null,
    /** 消息就近显示在哪张卡片；null = 页顶（通用消息） */
    val messageAnchor: SettingsMessageAnchor? = null,
    /** 消息序号：同文案连发两次也能重置消失计时 */
    val messageSeq: Long = 0L,
    /** 进行中的提示（自检/拉取）不自动消失，等结果消息来替换 */
    val messageAutoDismiss: Boolean = true,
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
        keyHeader = remoteApi.keyHeader(),
        keyInQuery = remoteApi.keyInQuery(),
        allowCleartext = remoteApi.allowCleartext(),
        customized = remoteApi.isCustomized(),
        platform = sourceSettings.platform().label,
        platformNote = sourceSettings.platform().capabilityNote,
        native = NativeSelfCheck.lastStatus?.summary ?: "尚未自检",
        remoteVersion = remoteConfig.config.value.version,
        remoteNote = remoteConfig.config.value.note,
        remoteChecked = formatCheckedAt(remoteConfig.lastCheckedAt),
        remoteUrl = remoteConfig.url,
        remoteOverrideBaseUrl = remoteConfig.baseUrlOverride(),
        remoteOverrideApiKey = remoteConfig.apiKeyOverride() != null,
        favorites = favorites.favorites().size,
        autoSkipOnError = playbackSettings.options().autoSkipOnError,
        shareAudioFocus = playbackSettings.options().audioFocus == AudioFocusBehavior.PAUSE,
        autoPlayOnStart = playbackSettings.options().autoPlayOnStart,
        cachedUrls = catching { urlResolver.size() }.getOrDefault(0),
    )

    /**
     * 只刷新只读字段，保留用户正在编辑、还没保存的输入。
     * 以前任何操作都整表 load()，改了 BASE_URL/API_KEY 没点应用，
     * 拨一下播放开关或拉一次远程配置，输入就被持久层的值抹掉了。
     */
    private fun refreshReadOnly(
        message: String? = null,
        autoDismiss: Boolean = true,
        anchor: SettingsMessageAnchor? = null,
    ) {
        val fresh = load()
        _state.update { current ->
            fresh.copy(
                baseUrl = current.baseUrl,
                apiKey = current.apiKey,
                keyHeader = current.keyHeader,
                keyInQuery = current.keyInQuery,
                // busy 态不被只读刷新抹掉，否则按钮会提前解禁
                testingConnection = current.testingConnection,
                runningReport = current.runningReport,
                refreshingRemote = current.refreshingRemote,
                clearingCache = current.clearingCache,
                message = message ?: current.message,
                messageAnchor = if (message != null) anchor else current.messageAnchor,
                messageSeq = if (message != null) current.messageSeq + 1 else current.messageSeq,
                messageAutoDismiss = if (message != null) autoDismiss else current.messageAutoDismiss,
            )
        }
    }

    private fun showMessage(
        text: String,
        autoDismiss: Boolean = true,
        anchor: SettingsMessageAnchor? = null,
    ) {
        _state.update {
            it.copy(
                message = text,
                messageAnchor = anchor,
                messageSeq = it.messageSeq + 1,
                messageAutoDismiss = autoDismiss,
            )
        }
    }

    /** 进页面时调用：平台/收藏数/远程配置等只读字段跟上最新值，不动未保存输入 */
    fun refresh() = refreshReadOnly()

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
        refreshReadOnly(message = "播放设置已更新", anchor = SettingsMessageAnchor.PLAYBACK)
    }

    /** 清空播放链接缓存：直链本来就不该长期留着（协议要求不超过 5 分钟） */
    fun clearUrlCache() {
        catching { urlResolver.clearAll() }
            .onSuccess {
                refreshReadOnly(message = "已清空播放链接缓存", anchor = SettingsMessageAnchor.URL_CACHE)
            }
            .onFailure {
                showMessage("清空失败：${it.message ?: "未知错误"}", anchor = SettingsMessageAnchor.URL_CACHE)
            }
    }

    // 输入长度上限：粘贴 MB 级文本不该把状态拖垮
    fun onBaseUrl(value: String) {
        _state.update { it.copy(baseUrl = value.take(MAX_FIELD_LENGTH)) }
    }

    fun onApiKey(value: String) {
        _state.update { it.copy(apiKey = value.take(MAX_FIELD_LENGTH)) }
    }

    fun onKeyHeader(value: String) {
        _state.update { it.copy(keyHeader = value.take(MAX_HEADER_LENGTH)) }
    }

    fun onKeyInQuery(value: Boolean) { _state.update { it.copy(keyInQuery = value) } }

    /** 明文 http 开关：改完立刻生效（OkHttp 每次请求都读一次设置） */
    fun onAllowCleartext(value: Boolean) {
        remoteApi.updateAllowCleartext(value)
        _state.update { it.copy(allowCleartext = value) }
    }

    fun save() {
        val snapshot = _state.value
        catching {
            remoteApi.update(snapshot.baseUrl, snapshot.apiKey, snapshot.keyHeader, snapshot.keyInQuery)
        }.onSuccess {
            // 保存后整表重读是安全的：输入已落盘，显示规范化后的值
            _state.value = load().copy(
                message = "已保存并生效",
                messageAnchor = SettingsMessageAnchor.API,
                messageSeq = snapshot.messageSeq + 1,
                testingConnection = snapshot.testingConnection,
                runningReport = snapshot.runningReport,
                refreshingRemote = snapshot.refreshingRemote,
                clearingCache = snapshot.clearingCache,
            )
        }.onFailure {
            showMessage("保存失败：${it.message ?: "未知错误"}", anchor = SettingsMessageAnchor.API)
        }
    }

    /**
     * 真机自检：跑一遍原生链路并导出报告到下载目录。
     *
     * 这台设备没有 adb/logcat，屏幕又能显示的字数有限，
     * 所以把完整证据落成文件，谁都能读（包括我自己）。
     * 原生运算 + MediaStore 写入都在 IO 调度器上跑，不占主线程。
     */
    fun runDeviceReport(context: android.content.Context) {
        if (_state.value.runningReport) return
        _state.update { it.copy(runningReport = true) }
        showMessage("正在跑真机自检…", autoDismiss = false, anchor = SettingsMessageAnchor.REPORT)
        val appContext = context.applicationContext
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { catching { OnDeviceReport.run(appContext) } }
                showMessage(
                    result.fold(
                        onSuccess = { "报告已存到 $it" },
                        onFailure = { "自检失败：${it.message}" },
                    ),
                    anchor = SettingsMessageAnchor.REPORT,
                )
            } finally {
                _state.update { it.copy(runningReport = false) }
            }
        }
    }

    fun resetApi() {
        catching { remoteApi.reset() }
            .onSuccess {
                val seq = _state.value.messageSeq
                _state.value = load().copy(
                    message = "已恢复打包时的默认配置",
                    messageAnchor = SettingsMessageAnchor.API,
                    messageSeq = seq + 1,
                    testingConnection = _state.value.testingConnection,
                    runningReport = _state.value.runningReport,
                    refreshingRemote = _state.value.refreshingRemote,
                    clearingCache = _state.value.clearingCache,
                )
            }
            .onFailure {
                showMessage("恢复默认失败：${it.message ?: "未知错误"}", anchor = SettingsMessageAnchor.API)
            }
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
        if (_state.value.testingConnection) return
        // 先把输入框里的值落盘，这样「测试」测的就是屏幕上看到的东西
        val snapshot = _state.value
        catching {
            remoteApi.update(snapshot.baseUrl, snapshot.apiKey, snapshot.keyHeader, snapshot.keyInQuery)
        }.onFailure {
            showMessage("保存输入失败：${it.message ?: "未知错误"}", anchor = SettingsMessageAnchor.API)
            return
        }
        _state.update { it.copy(testingConnection = true) }
        refreshReadOnly(
            message = "正在三层自检…",
            autoDismiss = false,
            anchor = SettingsMessageAnchor.API,
        )
        viewModelScope.launch {
            try {
                // 1) 搜索
                val searched = catching { netease.search("夜航星", 1, 1).songs.firstOrNull() }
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
                    catching {
                        val resolved = resolver.resolve(MusicPlatform.NETEASE, sample.id, AudioQuality.HIGH)
                        val head = "✓ 取链（${resolved.quality.apiValue}${if (resolved.encrypted) "·加密" else ""}）"
                        "$head · ${resolver.probeStream(resolved.url)}"
                    }.getOrElse { error ->
                        "✗ 取链：${error.message ?: "未知错误"}"
                    }
                }

                showMessage("$searchText · $chainText", anchor = SettingsMessageAnchor.API)
            } finally {
                _state.update { it.copy(testingConnection = false) }
            }
        }
    }

    /** 手动拉一次远程配置（热更新） */
    fun refreshRemoteConfig() {
        if (_state.value.refreshingRemote) return
        _state.update { it.copy(refreshingRemote = true) }
        viewModelScope.launch {
            try {
                showMessage(
                    "正在拉取远程配置…",
                    autoDismiss = false,
                    anchor = SettingsMessageAnchor.REMOTE,
                )
                val result = catching { remoteConfig.refresh() }
                    .getOrElse { error -> Result.failure(error) }
                result
                    .onSuccess { config ->
                        refreshReadOnly(
                            message = "✓ 远程配置已更新（v${config.version}）",
                            anchor = SettingsMessageAnchor.REMOTE,
                        )
                    }
                    .onFailure { error ->
                        refreshReadOnly(
                            message = "✗ 拉取失败：${error.message ?: "未知错误"}",
                            anchor = SettingsMessageAnchor.REMOTE,
                        )
                    }
            } finally {
                _state.update { it.copy(refreshingRemote = false) }
            }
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
        if (_state.value.clearingCache) return
        _state.update { it.copy(clearingCache = true) }
        viewModelScope.launch {
            try {
                val result = catching {
                    withContext(Dispatchers.IO) { imageLoaderHolder.clear() }
                    history.clear()
                }
                showMessage(
                    result.fold(
                        onSuccess = { "已清理图片缓存与搜索历史" },
                        onFailure = { "清理失败：${it.message ?: "未知错误"}" },
                    ),
                    anchor = SettingsMessageAnchor.CACHE,
                )
            } finally {
                _state.update { it.copy(clearingCache = false) }
            }
        }
    }

    /** 只清掉序号对应的那条消息，旧计时器不会把新消息提前清掉 */
    fun consumeMessage(seq: Long) {
        _state.update {
            if (it.messageSeq == seq) it.copy(message = null, messageAnchor = null) else it
        }
    }

    private companion object {
        const val MAX_FIELD_LENGTH = 512
        const val MAX_HEADER_LENGTH = 64
    }
}
