package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.ChartSummary
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.repository.CatalogRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.yieyu.core.domain.util.catching

/** 发现页：推荐歌单 + 榜单。两个接口各自可能挂，所以合成一次 state 之后再判断——只有一个失败时页面应该还能显示另一半，
 * 而不是整页白掉。 */
@HiltViewModel
class DiscoverViewModel @Inject constructor(
    private val catalog: CatalogRepository,
) : ViewModel() {

    data class State(
        val loading: Boolean = true,
        val playlists: List<OnlinePlaylist> = emptyList(),
        val charts: List<ChartSummary> = emptyList(),
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var refreshJob: Job? = null

    init {
        refresh()
    }

    fun refresh() {
        // 连点重试：取消上一次，旧请求回来也不能覆盖新状态
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val playlists = catching { catalog.personalizedPlaylists(12) }
                .getOrDefault(emptyList())
            val charts = catching { catalog.toplists() }.getOrDefault(emptyList())
            ensureActive()
            _state.update {
                it.copy(
                    loading = false,
                    playlists = playlists,
                    charts = charts.take(24),
                    // 两边都空才算错误；有一边能显示就正常呈现
                    error = "加载失败，检查网络后重试".takeIf { playlists.isEmpty() && charts.isEmpty() } ?: null,
                )
            }
        }
    }
}
