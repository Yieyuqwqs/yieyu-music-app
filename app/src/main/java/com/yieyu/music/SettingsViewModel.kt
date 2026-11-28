package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.SearchHistoryRepository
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
