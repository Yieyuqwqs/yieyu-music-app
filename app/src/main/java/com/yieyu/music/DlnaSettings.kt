package com.yieyu.music

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.util.DlnaProtocol
import com.yieyu.core.player.MusicPlayer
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
 * 发现局域网渲染器（电视/音箱）→ 把当前队列投过去连续播放。
 * 发现是页面级动作留在这里；投屏会话（队列/轮询续播/停投衔接）
 * 在进程级 [DlnaCastController]，离开本页投屏不停、回来状态还在。
 *
 * 如实边界（界面里也写明）：
 * - 渲染器自己拉直链，带防盗链请求头的直链它带不上，可能被源站拒；
 *   FLAC/WMA/OGG 等格式部分电视不支持，投之前就警告；
 * - 本地文件（content://）渲染器够不着，明确报错并跳过该曲；
 * - 投屏开始本机暂停，停投时本机对齐回远程曲目/进度（误差标注）。
 */
@HiltViewModel
class DlnaViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val castController: DlnaCastController,
) : ViewModel() {

    data class DiscoveryState(
        val discovering: Boolean = false,
        val renderers: List<DlnaProtocol.Renderer> = emptyList(),
        val discoveredOnce: Boolean = false,
        val message: String? = null,
        val error: String? = null,
    )

    private val _discovery = MutableStateFlow(DiscoveryState())
    val discovery: StateFlow<DiscoveryState> = _discovery.asStateFlow()

    /** 投屏会话状态（进程级，页面退出不丢） */
    val castState: StateFlow<DlnaCastState> = castController.state

    val playbackState = player.state

    fun discover(context: android.content.Context) {
        if (_discovery.value.discovering) return
        _discovery.update { it.copy(discovering = true, error = null, message = null) }
        viewModelScope.launch {
            runCatching { DlnaClient(context).discover() }
                .onSuccess { result ->
                    _discovery.update {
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
                    _discovery.update {
                        it.copy(
                            discovering = false,
                            discoveredOnce = true,
                            error = "发现失败：${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                }
        }
    }

    fun cast(renderer: DlnaProtocol.Renderer) = castController.cast(renderer)

    fun castQueueIndex(index: Int) = castController.castQueueIndex(index)

    fun pauseRenderer() = castController.pauseRenderer()

    fun resumeRenderer() = castController.resumeRenderer()

    fun stopCast() = castController.stopCast()

    fun previewVolume(percent: Float) = castController.previewVolume(percent)

    fun setVolume(percent: Float) = castController.setVolume(percent)

    fun pauseLocal() = castController.pauseLocal()
}

@Composable
fun DlnaSettingsSection(viewModel: DlnaViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val discovery by viewModel.discovery.collectAsStateWithLifecycle()
    val cast by viewModel.castState.collectAsStateWithLifecycle()
    val playback by viewModel.playbackState.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current

    Column {
        SettingsNote(
            "把当前队列推到同一 WiFi 下的电视/音箱（DLNA/UPnP）连续播放，" +
                "播完按当前播放模式自动下一首，离开本页投屏不停。" +
                "渲染器自己拉播放直链：带防盗链请求头的直链可能被源站拒，" +
                "本地文件投不了（会自动跳过并说明）；投屏开始本机暂停，" +
                "停止投屏时本机对齐回电视的曲目与进度。",
        )
        SettingsInfoRow(
            "当前歌曲",
            playback.currentSong?.let { "${it.title} · ${it.artist}" } ?: "无（先播放一首）",
        )
        Button(
            onClick = { viewModel.discover(context) },
            enabled = !discovery.discovering,
        ) {
            Text(if (discovery.discovering) "正在发现渲染器…" else "发现渲染器")
        }
        discovery.renderers.forEach { renderer ->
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
                    onClick = { viewModel.cast(renderer) },
                    enabled = !cast.busy &&
                        renderer.avTransportControlUrl != null &&
                        playback.currentSong != null,
                ) {
                    Text(
                        if (cast.renderer?.descriptionUrl ==
                            renderer.descriptionUrl
                        ) {
                            "重新投屏"
                        } else {
                            "投屏"
                        },
                    )
                }
            }
        }
        if (discovery.discoveredOnce &&
            discovery.renderers.isEmpty() &&
            !discovery.discovering
        ) {
            SettingsNote("没有可用渲染器（原因见上方提示，确认同 WiFi 且设备支持 DLNA）。")
        }
        discovery.message?.let { SettingsNote(it) }
        discovery.error?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        cast.renderer?.let { renderer ->
            SettingsInfoRow(
                "正在投屏",
                "${renderer.name} · ${remoteStateLabel(cast.remoteState)}" +
                    remoteProgressLabel(cast),
            )
            Row {
                if (cast.remoteState == DlnaProtocol.TransportState.PAUSED) {
                    TextButton(
                        onClick = { viewModel.resumeRenderer() },
                        enabled = !cast.busy,
                    ) { Text("恢复渲染器") }
                } else {
                    TextButton(
                        onClick = { viewModel.pauseRenderer() },
                        enabled = !cast.busy,
                    ) { Text("暂停渲染器") }
                }
                TextButton(
                    onClick = { viewModel.stopCast() },
                    enabled = !cast.busy,
                ) { Text("停止投屏回本机") }
                TextButton(onClick = { viewModel.pauseLocal() }) {
                    Text("暂停本机")
                }
            }
            if (renderer.renderingControlUrl != null) {
                Text("渲染器音量", style = MaterialTheme.typography.bodyMedium)
                CapsuleSlider(
                    value = cast.volumePercent,
                    onValueChange = { viewModel.previewVolume(it) },
                    onValueChangeFinished = {
                        viewModel.setVolume(cast.volumePercent)
                    },
                    valueRange = 0f..100f,
                )
            } else {
                SettingsNote("这台渲染器不支持远程调音量，请用设备遥控器。")
            }
            Text(
                "投屏队列（点一首立即切到电视播）",
                style = MaterialTheme.typography.bodyMedium,
            )
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                itemsIndexed(
                    cast.queue,
                    key = { index, song ->
                        "cast:${song.source.name}:${song.id}#$index"
                    },
                ) { index, song ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = (if (index == cast.index) "▶ " else "") +
                                    "${index + 1}. ${song.title}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (index == cast.index) {
                                    tokens.accent
                                } else {
                                    tokens.onBackground
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                song.artist,
                                style = MaterialTheme.typography.labelSmall,
                                color = tokens.onBackgroundVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(
                            onClick = { viewModel.castQueueIndex(index) },
                            enabled = !cast.busy && index != cast.index,
                        ) { Text(if (index == cast.index) "投屏中" else "点播") }
                    }
                }
            }
        }
        cast.message?.let { SettingsNote(it) }
        cast.error?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

private fun remoteStateLabel(state: DlnaProtocol.TransportState): String =
    when (state) {
        DlnaProtocol.TransportState.PLAYING -> "播放中"
        DlnaProtocol.TransportState.PAUSED -> "已暂停"
        DlnaProtocol.TransportState.STOPPED -> "已停止"
        DlnaProtocol.TransportState.TRANSITIONING -> "切换中"
        DlnaProtocol.TransportState.NO_MEDIA -> "无媒体"
        DlnaProtocol.TransportState.UNKNOWN -> "状态未知"
    }

private fun remoteProgressLabel(cast: DlnaCastState): String {
    if (cast.remotePositionMs < 0L) return ""
    fun clock(ms: Long): String {
        val totalSec = (ms / 1_000L).coerceAtLeast(0L)
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }
    return if (cast.remoteDurationMs > 0L) {
        " · ${clock(cast.remotePositionMs)}/${clock(cast.remoteDurationMs)}"
    } else {
        " · ${clock(cast.remotePositionMs)}"
    }
}
