package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.network.lxs.LxSourceGateway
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
    private val gateway: LxSourceGateway,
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
     * 一键验证「地址 + 密钥」：
     * `/api/v0/` 不需要密钥（能证明地址对不对），再打一次取流接口看 403（证明密钥对不对）。
     */
    fun testConnection() {
        // 先把输入框里的值落盘，这样「测试」测的就是屏幕上看到的东西
        val snapshot = _state.value
        remoteApi.update(snapshot.baseUrl, snapshot.apiKey, snapshot.keyHeader, snapshot.keyInQuery)
        _state.value = load().copy(message = "正在连接网关…")
        viewModelScope.launch {
            val table = runCatching { gateway.sourceTable() }.getOrNull()
            if (table == null) {
                _state.value = _state.value.copy(
                    message = "✗ 连不上网关：检查 BASE_URL（当前 ${_state.value.baseUrl}）",
                )
                return@launch
            }
            val keyOk = runCatching { gateway.verifyKey() }.getOrDefault(false)
            val version = table.version ?: "?"
            val sources = table.sources.keys.joinToString("/").ifBlank { "（网关没配置音源）" }
            _state.value = _state.value.copy(
                message = if (keyOk) {
                    "✓ 网关 $version · 音源 $sources · 密钥有效"
                } else {
                    "✗ 网关 $version 可达，但密钥无效：填 API_KEY（请求头 ${_state.value.keyHeader}）"
                },
            )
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
