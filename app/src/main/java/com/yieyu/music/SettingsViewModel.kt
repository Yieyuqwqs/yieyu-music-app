package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.MusicSourceSettings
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
    val customized: Boolean = false,
    val platform: String = "",
    /** C/C++ 引擎自检结果（启动时跑一次） */
    val native: String = "",
    /** 热更新（远程配置）状态 */
    val remoteVersion: Int = 0,
    val remoteNote: String? = null,
    val remoteChecked: String = "从未",
    val remoteUrl: String = "",
    val favorites: Int = 0,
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
        customized = remoteApi.isCustomized(),
        platform = sourceSettings.platform().label,
        native = NativeSelfCheck.lastStatus?.summary ?: "尚未自检",
        remoteVersion = remoteConfig.config.value.version,
        remoteNote = remoteConfig.config.value.note,
        remoteChecked = formatCheckedAt(remoteConfig.lastCheckedAt),
        remoteUrl = remoteConfig.url,
        favorites = favorites.favorites().size,
    )

    fun onBaseUrl(value: String) { _state.value = _state.value.copy(baseUrl = value) }
    fun onApiKey(value: String) { _state.value = _state.value.copy(apiKey = value) }
    fun onKeyHeader(value: String) { _state.value = _state.value.copy(keyHeader = value) }
    fun onKeyInQuery(value: Boolean) { _state.value = _state.value.copy(keyInQuery = value) }

    fun save() {
        val snapshot = _state.value
        remoteApi.update(snapshot.baseUrl, snapshot.apiKey, snapshot.keyHeader, snapshot.keyInQuery)
        _state.value = load().copy(message = "已保存并生效")
    }

    fun resetApi() {
        remoteApi.reset()
        _state.value = load().copy(message = "已恢复打包时的默认配置")
    }

    /**
     * 一键验证两件事：
     * 1. **解析服务**能不能用（地址 + 密钥）—— 拿一首真实存在的歌试解析
     * 2. **客户端搜索**通不通 —— 搜索是客户端自己打的网易云接口，跟解析服务无关
     */
    fun testConnection() {
        // 先把输入框里的值落盘，这样「测试」测的就是屏幕上看到的东西
        val snapshot = _state.value
        remoteApi.update(snapshot.baseUrl, snapshot.apiKey, snapshot.keyHeader, snapshot.keyInQuery)
        _state.value = load().copy(message = "正在测试…")
        viewModelScope.launch {
            val probe = resolver.probe()
            val searchOk = runCatching { netease.search("测试", 1, 1) }.isSuccess
            val searchText = if (searchOk) "搜索可用（网易云·客户端）" else "搜索不可用（网易云接口连不上）"
            _state.value = _state.value.copy(
                message = if (probe.kind != null) {
                    "✓ ${probe.message.replace("✓ ", "")} · $searchText"
                } else {
                    "${probe.message} · $searchText"
                },
            )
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
