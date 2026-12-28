package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.components.MenuRow
import com.yieyu.feature.player.components.PlayerSheet
import com.yieyu.feature.player.components.SheetHeader

@Composable
internal fun PlayerOverlayTable(specs: List<OverlaySpec>) {
    specs.filter { it.visible }.forEach { spec ->
        key(spec.id) { spec.content() }
    }
}

/**
 * 「更多」菜单行描述符（批 C 表驱动）：五区行清单声明式列出，id 序列守卫
 * 钉住入口与顺序；双态图标/文案/副标收口进 alt 字段（收藏、EQ 启用、
 * 无歌词提示），条件行进 visible。chevron 行点按仍是原地切区
 * （MoreSection ROOT↔子区 + 返回上一层），描述符只带标记与原 onClick，
 * 不改导航形态。bespoke 段（芯片流、各音效小节）走 Custom 逃生口。
 */
private sealed interface MoreRowSpec {
    val id: String
    val visible: Boolean

    data class Menu(
        override val id: String,
        val icon: ImageVector,
        val label: String,
        val onClick: () -> Unit,
        val sublabel: String? = null,
        val altIcon: ImageVector? = null,
        val altLabel: String? = null,
        val altSublabel: String? = null,
        val useAlt: Boolean = false,
        val enabled: Boolean = true,
        val chevron: Boolean = false,
        override val visible: Boolean = true,
    ) : MoreRowSpec

    data class Switch(
        override val id: String,
        val label: String,
        val checked: Boolean,
        val onCheckedChange: (Boolean) -> Unit,
        val sublabel: String? = null,
        override val visible: Boolean = true,
    ) : MoreRowSpec

    data class Gap(
        override val id: String,
        val height: Dp,
        override val visible: Boolean = true,
    ) : MoreRowSpec

    data class Custom(
        override val id: String,
        override val visible: Boolean = true,
        val content: @Composable () -> Unit,
    ) : MoreRowSpec
}

@Composable
internal fun PlayerOverlays(
    overlays: PlayerOverlayState,
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    spectrumFlow: StateFlow<FloatArray>,
    beatPulseFlow: StateFlow<Float>,
    beatPulseEnabled: Boolean,
    coverColor: Color,
    coverStyle: CoverStyle,
    spectrumStyle: SpectrumStyle,
    showLyrics: Boolean,
    showSpectrum: Boolean,
    lyricAnimationEnabled: Boolean,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
    onOpenLyricSettings: () -> Unit,
    onCoverStyleChange: (CoverStyle) -> Unit,
    onSpectrumStyleChange: (SpectrumStyle) -> Unit,
    onShowLyricsChange: (Boolean) -> Unit,
    onShowSpectrumChange: (Boolean) -> Unit,
    onLyricAnimationChange: (Boolean) -> Unit,
    onLoadCrossSource: (suspend (Song) -> List<com.yieyu.core.domain.util.CrossSourceCandidate>)?,
    onImportEqCurves: (List<com.yieyu.core.domain.model.EqCurve>) -> Int,
) {
    val tokens = LocalYieYuTokens.current
    val context = LocalContext.current
    // 浮层表：顺序即叠放顺序，visible 独立、可叠放，不互斥
    PlayerOverlayTable(
        listOf(
            OverlaySpec(id = "overlay.tuning", visible = state.showTuning) {
                PlayerSheet(onDismiss = { onIntent(PlayerIntent.ToggleTuning) }) {
                    SheetHeader(title = "音质", onClose = {
                        onIntent(PlayerIntent.ToggleTuning)
                    })
                    QualitySection(state = state, onIntent = onIntent)
                    Spacer(Modifier.height(12.dp))
                }
            },
            OverlaySpec(
                id = "overlay.more",
                visible = overlays.moreSection != null,
            ) {
                overlays.moreSection?.let { section ->
                    MoreSheet(
                        section = section,
                        state = state,
                        positionFlow = positionFlow,
                        coverStyle = coverStyle,
                        spectrumStyle = spectrumStyle,
                        showLyrics = showLyrics,
                        showSpectrum = showSpectrum,
                        lyricAnimationEnabled = lyricAnimationEnabled,
                        onSectionChange = { overlays.moreSection = it },
                        onDismiss = { overlays.moreSection = null },
                        onIntent = onIntent,
                        onCoverStyleChange = onCoverStyleChange,
                        onSpectrumStyleChange = onSpectrumStyleChange,
                        onShowLyricsChange = onShowLyricsChange,
                        onShowSpectrumChange = onShowSpectrumChange,
                        onLyricAnimationChange = onLyricAnimationChange,
                        onOpenQueue = {
                            overlays.moreSection = null
                            onOpenQueue()
                        },
                        onOpenArtist = {
                            overlays.moreSection = null
                            state.song?.let(onOpenArtist)
                        },
                        onOpenAlbum = {
                            overlays.moreSection = null
                            state.song?.let(onOpenAlbum)
                        },
                        onOpenLyricSettings = {
                            overlays.moreSection = null
                            onOpenLyricSettings()
                        },
                        onAddToPlaylist = {
                            overlays.moreSection = null
                            overlays.playlistTarget = state.song
                        },
                        onLyricPoster = {
                            overlays.moreSection = null
                            overlays.showLyricPoster = true
                        },
                        onLyricVideo = {
                            overlays.moreSection = null
                            overlays.showLyricVideo = true
                        },
                        onSongNotes = {
                            overlays.moreSection = null
                            overlays.showSongNotes = true
                        },
                        onSongStory = {
                            overlays.moreSection = null
                            overlays.showSongStory = true
                        },
                        onInfo = {
                            overlays.moreSection = null
                            overlays.showInfo = true
                        },
                        onShare = {
                            overlays.moreSection = null
                            state.song?.let { shareSong(context, it) }
                        },
                        onQuality = {
                            overlays.moreSection = null
                            onIntent(PlayerIntent.ToggleTuning)
                        },
                        onEqEditor = {
                            overlays.moreSection = null
                            onIntent(PlayerIntent.ToggleEqEditor)
                        },
                        onComments = {
                            overlays.moreSection = null
                            overlays.showComments = true
                        },
                        onFluidVisualizer = {
                            overlays.moreSection = null
                            overlays.showFluidVisualizer = true
                        },
                        onCrossSource = onLoadCrossSource?.let {
                            {
                                overlays.moreSection = null
                                overlays.showCrossSource = true
                            }
                        },
                    )
                }
            },
            OverlaySpec(
                id = "overlay.crosssource",
                visible = overlays.showCrossSource && onLoadCrossSource != null,
            ) {
                state.song?.let { song ->
                    CrossSourceSheet(
                        song = song,
                        actualSource = state.actualSource,
                        onLoad = { onLoadCrossSource?.invoke(song) ?: emptyList() },
                        onPick = { candidate ->
                            overlays.showCrossSource = false
                            onIntent(PlayerIntent.PlayCrossSource(candidate))
                        },
                        onDismiss = { overlays.showCrossSource = false },
                    )
                }
            },
            OverlaySpec(
                id = "overlay.fluid",
                visible = overlays.showFluidVisualizer,
            ) {
                FluidVisualizer(
                    spectrumFlow = spectrumFlow,
                    beatPulseFlow = beatPulseFlow,
                    beatPulseEnabled = beatPulseEnabled,
                    title = state.song?.title,
                    artist = state.song?.artist,
                    coverColor = coverColor,
                    onExit = { overlays.showFluidVisualizer = false },
                )
            },
            OverlaySpec(
                id = "overlay.playlist",
                visible = overlays.playlistTarget != null,
            ) {
                overlays.playlistTarget?.let { target ->
                    PlayerSheet(onDismiss = { overlays.playlistTarget = null }) {
                        SheetHeader(
                            title = "加入歌单",
                            onClose = { overlays.playlistTarget = null },
                        )
                        if (state.playlists.isEmpty()) {
                            Text(
                                text = "还没有自建歌单，先新建一个",
                                style = MaterialTheme.typography.bodyMedium,
                                color = tokens.onBackgroundVariant,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                        state.playlists.forEach { playlist ->
                            MenuRow(
                                icon = Icons.Filled.QueueMusic,
                                label = playlist.name,
                                sublabel = "${playlist.songs.size} 首",
                                onClick = {
                                    onIntent(PlayerIntent.AddToPlaylist(playlist.id, target))
                                    overlays.playlistTarget = null
                                },
                            )
                        }
                        MenuRow(
                            icon = Icons.Filled.Add,
                            label = "新建歌单并加入",
                            onClick = { overlays.showCreatePlaylist = true },
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                }
            },
            OverlaySpec(
                id = "overlay.createplaylist",
                visible = overlays.showCreatePlaylist,
            ) {
                var name by remember { mutableStateOf("") }
                AlertDialog(
                    onDismissRequest = { overlays.showCreatePlaylist = false },
                    title = { Text("新建歌单") },
                    text = {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text("歌单名") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                onIntent(
                                    PlayerIntent.CreatePlaylistAndAdd(
                                        name,
                                        overlays.playlistTarget,
                                    ),
                                )
                                overlays.showCreatePlaylist = false
                                overlays.playlistTarget = null
                            },
                            enabled = name.isNotBlank(),
                        ) { Text("新建并加入") }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { overlays.showCreatePlaylist = false },
                        ) { Text("算了") }
                    },
                )
            },
            OverlaySpec(id = "overlay.volume", visible = overlays.showVolume) {
                VolumeDialog(onDismiss = { overlays.showVolume = false })
            },
            OverlaySpec(id = "overlay.info", visible = overlays.showInfo) {
                SongInfoDialog(state = state, onDismiss = { overlays.showInfo = false })
            },
            // 评论面板：切歌时跟随新歌重载（CommentSheet 内按 songKey 处理），不串话
            OverlaySpec(id = "overlay.comments", visible = overlays.showComments) {
                state.song?.let { song ->
                    CommentSheet(
                        song = song,
                        onDismiss = { overlays.showComments = false },
                    )
                }
            },
            OverlaySpec(id = "overlay.poster", visible = overlays.showLyricPoster) {
                LyricPosterDialog(
                    state = state,
                    positionFlow = positionFlow,
                    coverColor = coverColor,
                    onDismiss = { overlays.showLyricPoster = false },
                )
            },
            OverlaySpec(id = "overlay.video", visible = overlays.showLyricVideo) {
                LyricVideoDialog(
                    state = state,
                    positionFlow = positionFlow,
                    coverColor = coverColor,
                    onDismiss = { overlays.showLyricVideo = false },
                )
            },
            OverlaySpec(id = "overlay.notes", visible = overlays.showSongNotes) {
                state.song?.let { song ->
                    SongNotesSheet(
                        song = song,
                        positionFlow = positionFlow,
                        onSeek = { onIntent(PlayerIntent.SeekCommit(it)) },
                        onDismiss = { overlays.showSongNotes = false },
                    )
                }
            },
            OverlaySpec(id = "overlay.story", visible = overlays.showSongStory) {
                SongStoryDialog(
                    state = state,
                    coverColor = coverColor,
                    onDismiss = { overlays.showSongStory = false },
                )
            },
            OverlaySpec(id = "overlay.eq", visible = state.showEqEditor) {
                EqEditor(
                    gains = state.eqGains,
                    enabled = state.eqEnabled,
                    preset = state.eqPreset,
                    customName = state.eqCustomName,
                    customPresets = state.customEqPresets,
                    onGainsChanged = { gains, commit ->
                        onIntent(PlayerIntent.EqGainsChanged(gains, commit))
                    },
                    onEnabled = { onIntent(PlayerIntent.EqEnabledChanged(it)) },
                    onPreset = { onIntent(PlayerIntent.EqPresetChanged(it)) },
                    onCustomApplied = { onIntent(PlayerIntent.EqCustomApplied(it)) },
                    onSaveCustom = { onIntent(PlayerIntent.EqCustomSaveRequested(it)) },
                    onDeleteCustom = { onIntent(PlayerIntent.EqCustomDeleted(it)) },
                    onImportCurves = onImportEqCurves,
                    onResetGains = { onIntent(PlayerIntent.ResetEqGains) },
                    onClose = { onIntent(PlayerIntent.ToggleEqEditor) },
                )
            },
        ),
    )
}

/** 封面模式顶栏：左下拉收起，右信息 + 分享（对齐参考截图） */
