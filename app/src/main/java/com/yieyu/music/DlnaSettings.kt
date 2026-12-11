package com.yieyu.music

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.util.DlnaProtocol
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.LocalYieYuTokens
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * DLNA 投屏（播放设置 → DLNA 投屏小节）：
 * 发现局域网渲染器（电视/音箱）→ 把当前曲直链推过去播放。
 *
 * 如实边界（界面里也写明）：
 * - 渲染器自己拉直链，带防盗链请求头的直链它带不上，可能被源站拒；
 * - 本地文件（content://）渲染器够不着，明确报错不假装；
 * - 投屏后本机播放不自动停（两边都会响），界面给「暂停本机」按钮。
 */
@HiltViewModel
class DlnaViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val playUrlProvider: PlayUrlProvider,
) : ViewModel() {

    data class UiState(
        val discovering: Boolean = false,
        val renderers: List<DlnaProtocol.Renderer> = emptyList(),
        val discoveredOnce: Boolean = false,
        val activeRenderer: DlnaProtocol.Renderer? = null,
        val busy: Boolean = false,
        val message: String? = null,
        val error: String? = null,
        val volumePercent: Float = 50f,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    val playbackState = player.state

    fun discover(context: android.content.Context) {
        if (_state.value.discovering) return
        _state.update { it.copy(discovering = true, error = null, message = null) }
        viewModelScope.launch {
            runCatching { DlnaClient(context).discover() }
                .onSuccess { result ->
                    _state.update {
                        it.copy(
                            discovering = false,
                            discoveredOnce = true,
                            renderers = result.renderers,
                            message = when {
                                result.renderers.isEmpty() ->
                                    "没发现渲染器：确认电视/音箱已开机、与手机在同一 WiFi，" +
                                        "且设备支持 DLNA/UPnP 投屏"
                                result.unresponsiveCount > 0 ->
                                    "发现 ${result.renderers.size} 台，另有 " +
                                        "${result.unresponsiveCount} 台没响应描述拉取"
                                else -> "发现 ${result.renderers.size} 台渲染器"
                            },
                        )
                    }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(
                            discovering = false,
                            discoveredOnce = true,
                            error = "发现失败：${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                }
        }
    }

    fun cast(context: android.content.Context, renderer: DlnaProtocol.Renderer) {
        val song = player.state.value.currentSong
        if (song == null) {
            _state.update { it.copy(error = "当前没有歌曲，先播放一首再投屏") }
            return
        }
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, message = null) }
        viewModelScope.launch {
            runCatching {
                val resolved = playUrlProvider.resolve(
                    song,
                    player.state.value.effectiveQuality,
                )
                if (!resolved.url.startsWith("http://") &&
                    !resolved.url.startsWith("https://")
                ) {
                    throw IllegalStateException(
                        "当前曲是本地文件，渲染器够不着本机文件，无法投屏；" +
                            "播一首在线歌曲再试",
                    )
                }
                DlnaClient(context).cast(
                    renderer = renderer,
                    url = resolved.url,
                    title = song.title,
                    artist = song.artist,
                    album = song.album,
                    durationMs = song.durationMs,
                    coverUrl = song.coverUrl,
                )
                resolved.headers.isNotEmpty()
            }.onSuccess { hadHeaders ->
                _state.update {
                    it.copy(
                        busy = false,
                        activeRenderer = renderer,
                        message = "已推送到「${renderer.name}」" +
                            if (hadHeaders) {
                                "。注意：这首歌的直链带防盗链请求头，渲染器带不上，" +
                                    "若电视没声音多半是被源站拒了"
                            } else {
                                ""
                            },
                    )
                }
            }.onFailure { e ->
                _state.update {
                    it.copy(
                        busy = false,
                        error = "投屏失败：${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    fun pauseRenderer(context: android.content.Context) =
        rendererAction(context, "已暂停渲染器") { client, renderer ->
            client.pause(renderer)
        }

    fun stopRenderer(context: android.content.Context) =
        rendererAction(context, "已停止渲染器") { client, renderer ->
            client.stop(renderer)
            _state.update { it.copy(activeRenderer = null) }
        }

    /** 拖动中只更新本地值，松手才发 SOAP，避免拖动事件率打爆渲染器 */
    fun previewVolume(percent: Float) {
        _state.update { it.copy(volumePercent = percent) }
    }

    fun setVolume(context: android.content.Context, percent: Float) {
        _state.update { it.copy(volumePercent = percent) }
        val renderer = _state.value.activeRenderer ?: return
        viewModelScope.launch {
            runCatching {
                DlnaClient(context).setVolume(renderer, percent.toInt())
            }.onFailure { e ->
                _state.update {
                    it.copy(error = "调音量失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    fun pauseLocal() = player.pause()

    private fun rendererAction(
        context: android.content.Context,
        successMessage: String,
        action: suspend (DlnaClient, DlnaProtocol.Renderer) -> Unit,
    ) {
        val renderer = _state.value.activeRenderer ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching { action(DlnaClient(context), renderer) }
                .onSuccess {
                    _state.update { it.copy(busy = false, message = successMessage) }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(
                            busy = false,
                            error = "操作失败：${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                }
        }
    }
}

@Composable
fun DlnaSettingsSection(viewModel: DlnaViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val playback by viewModel.playbackState.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current

    Column {
        SettingsNote(
            "把当前歌曲推到同一 WiFi 下的电视/音箱（DLNA/UPnP）播放。" +
                "渲染器自己拉播放直链：带防盗链请求头的直链可能被源站拒，" +
                "本地文件投不了；投屏后本机不会自动停，需要时点「暂停本机」。",
        )
        SettingsInfoRow(
            "当前歌曲",
            playback.currentSong?.let { "${it.title} · ${it.artist}" } ?: "无（先播放一首）",
        )
        Button(
            onClick = { viewModel.discover(context) },
            enabled = !state.discovering,
        ) {
            Text(if (state.discovering) "正在发现渲染器…" else "发现渲染器")
        }
        state.renderers.forEach { renderer ->
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(renderer.name, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = listOfNotNull(
                            renderer.manufacturer,
                            DlnaProtocol.hostOf(renderer.descriptionUrl),
                            if (renderer.avTransportControlUrl == null) {
                                "未声明 AVTransport，投不了"
                            } else {
                                null
                            },
                        ).joinToString(" · "),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onBackgroundVariant,
                    )
                }
                TextButton(
                    onClick = { viewModel.cast(context, renderer) },
                    enabled = !state.busy &&
                        renderer.avTransportControlUrl != null &&
                        playback.currentSong != null,
                ) { Text("投屏") }
            }
        }
        if (state.discoveredOnce && state.renderers.isEmpty() && !state.discovering) {
            SettingsNote("没有可用渲染器（原因见上方提示，确认同 WiFi 且设备支持 DLNA）。")
        }
        state.activeRenderer?.let { renderer ->
            SettingsInfoRow("正在投屏", renderer.name)
            Row {
                TextButton(
                    onClick = { viewModel.pauseRenderer(context) },
                    enabled = !state.busy,
                ) { Text("暂停渲染器") }
                TextButton(
                    onClick = { viewModel.stopRenderer(context) },
                    enabled = !state.busy,
                ) { Text("停止渲染器") }
                TextButton(onClick = { viewModel.pauseLocal() }) { Text("暂停本机") }
            }
            if (renderer.renderingControlUrl != null) {
                Text("渲染器音量", style = MaterialTheme.typography.bodyMedium)
                CapsuleSlider(
                    value = state.volumePercent,
                    onValueChange = { viewModel.previewVolume(it) },
                    onValueChangeFinished = {
                        viewModel.setVolume(context, state.volumePercent)
                    },
                    valueRange = 0f..100f,
                )
            } else {
                SettingsNote("这台渲染器不支持远程调音量，请用设备遥控器。")
            }
        }
        state.message?.let { SettingsNote(it) }
        state.error?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
