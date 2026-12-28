package com.yieyu.feature.player.sections

import android.media.AudioManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Comment
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.NoteAlt
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.components.MenuRow
import com.yieyu.feature.player.components.PlayerSheet
import com.yieyu.feature.player.components.SheetHeader
import com.yieyu.feature.player.components.SwitchRow

@Composable
internal fun MoreRows(rows: List<MoreRowSpec>) {
    rows.filter { it.visible }.forEach { spec ->
        key(spec.id) {
            when (spec) {
                is MoreRowSpec.Menu -> MenuRow(
                    icon = when {
                        spec.useAlt -> spec.altIcon ?: spec.icon
                        else -> spec.icon
                    },
                    label = when {
                        spec.useAlt -> spec.altLabel ?: spec.label
                        else -> spec.label
                    },
                    onClick = spec.onClick,
                    sublabel = when {
                        spec.useAlt -> spec.altSublabel
                        else -> spec.sublabel
                    },
                    enabled = spec.enabled,
                    chevron = spec.chevron,
                )
                is MoreRowSpec.Switch -> SwitchRow(
                    label = spec.label,
                    checked = spec.checked,
                    onCheckedChange = spec.onCheckedChange,
                    sublabel = spec.sublabel,
                )
                is MoreRowSpec.Gap -> Spacer(Modifier.height(spec.height))
                is MoreRowSpec.Custom -> spec.content()
            }
        }
    }
}

/** 横滑分页的两面：封面面在左、歌词面在右 */
private enum class PagerSide { COVER, LYRICS }

// ---------- 封面↔歌词横滑分页判定（纯逻辑，单测钉住） ----------

/** 松手翻页位移阈值（占内容宽比例）；甩动可提前翻页 */
internal const val PAGER_FLIP_FRACTION = 0.28f

/** 越界橡皮筋：有效区间内 1:1，超出部分只跟 0.35 手 */
@Composable
internal fun MoreSheet(
    section: MoreSection,
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    coverStyle: CoverStyle,
    spectrumStyle: SpectrumStyle,
    showLyrics: Boolean,
    showSpectrum: Boolean,
    lyricAnimationEnabled: Boolean,
    onSectionChange: (MoreSection) -> Unit,
    onDismiss: () -> Unit,
    onIntent: (PlayerIntent) -> Unit,
    onCoverStyleChange: (CoverStyle) -> Unit,
    onSpectrumStyleChange: (SpectrumStyle) -> Unit,
    onShowLyricsChange: (Boolean) -> Unit,
    onShowSpectrumChange: (Boolean) -> Unit,
    onLyricAnimationChange: (Boolean) -> Unit,
    onOpenQueue: () -> Unit,
    onOpenArtist: () -> Unit,
    onOpenAlbum: () -> Unit,
    onOpenLyricSettings: () -> Unit = {},
    onAddToPlaylist: () -> Unit,
    onLyricPoster: () -> Unit,
    onLyricVideo: () -> Unit = {},
    onSongNotes: () -> Unit = {},
    onSongStory: () -> Unit = {},
    onInfo: () -> Unit,
    onShare: () -> Unit,
    onQuality: () -> Unit,
    onEqEditor: () -> Unit,
    onComments: () -> Unit,
    /** 手动换源入口；null 不显示（本地文件/未接线） */
    onCrossSource: (() -> Unit)? = null,
    onFluidVisualizer: () -> Unit = {},
) {
    val tokens = LocalYieYuTokens.current
    PlayerSheet(onDismiss = onDismiss) {
        SheetHeader(
            title = section.title,
            onBack = section.takeUnless { it == MoreSection.ROOT }
                ?.let { { onSectionChange(MoreSection.ROOT) } },
            onClose = onDismiss,
        )
        when (section) {
            MoreSection.ROOT -> MoreRows(
                listOf(
                    MoreRowSpec.Menu(
                        id = "more.root.playback",
                        icon = Icons.Filled.Speed,
                        label = "播放",
                        sublabel = "倍速 / 变调 / 定时 / A-B / 播客 / 倒放",
                        chevron = true,
                        onClick = { onSectionChange(MoreSection.PLAYBACK) },
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.audio",
                        icon = Icons.Filled.GraphicEq,
                        label = "音效",
                        sublabel = "EQ / 混响 / 环绕 / 响度 / 耳机 / 平衡单耳 / 音质",
                        chevron = true,
                        onClick = { onSectionChange(MoreSection.AUDIO) },
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.song",
                        icon = Icons.Filled.MusicNote,
                        label = "歌曲",
                        sublabel = "收藏 / 下载 / 加歌单 / 换源 / 海报 / 视频 / 笔记 / 故事",
                        chevron = true,
                        onClick = { onSectionChange(MoreSection.SONG) },
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.display",
                        icon = Icons.Filled.Visibility,
                        label = "显示",
                        sublabel = "封面形态 / 频谱 / 歌词显示设置",
                        chevron = true,
                        onClick = { onSectionChange(MoreSection.DISPLAY) },
                    ),
                    MoreRowSpec.Gap(id = "more.root.gap", height = 8.dp),
                    MoreRowSpec.Menu(
                        id = "more.root.queue",
                        icon = Icons.Filled.QueueMusic,
                        label = "播放队列",
                        onClick = onOpenQueue,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.info",
                        icon = Icons.Filled.Info,
                        label = "歌曲信息",
                        onClick = onInfo,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.comments",
                        icon = Icons.Filled.Comment,
                        label = "评论",
                        sublabel = state.song?.source?.label?.let { "$it · 只读" },
                        enabled = state.song != null,
                        onClick = onComments,
                    ),
                ),
            )
            MoreSection.PLAYBACK -> MoreRows(
                listOf(
                    MoreRowSpec.Menu(
                        id = "more.playback.mode",
                        icon = state.playMode.icon(),
                        label = "循环模式",
                        sublabel = state.playMode.label,
                        onClick = { onIntent(PlayerIntent.CyclePlayMode) },
                    ),
                    MoreRowSpec.Custom(id = "more.playback.status.custom") {
                        PlaybackFeatureStatus(
                            speed = state.speed,
                            pitchSemitones = state.pitchSemitones,
                            sleepAfterCurrent = state.sleepAfterCurrent,
                            sleepRemainingMs = state.sleepRemainingMs,
                            abLoopA = state.abLoopA,
                            abLoopB = state.abLoopB,
                        )
                    },
                    MoreRowSpec.Custom(id = "more.playback.tools.custom") {
                        PlaybackToolsSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.playback.podcast.custom") {
                        PodcastSection(
                            state = state,
                            positionFlow = positionFlow,
                            onIntent = onIntent,
                        )
                    },
                    MoreRowSpec.Custom(id = "more.playback.reverse.custom") {
                        ReverseSection(
                            state = state,
                            positionFlow = positionFlow,
                            onIntent = onIntent,
                        )
                    },
                ),
            )
            MoreSection.AUDIO -> MoreRows(
                listOf(
                    MoreRowSpec.Menu(
                        id = "more.audio.quality",
                        icon = Icons.Filled.HighQuality,
                        label = "音质",
                        sublabel = "当前 ${state.quality.label}" +
                            (state.actualQuality?.let { " · 实际 ${it.label}" } ?: ""),
                        chevron = true,
                        onClick = onQuality,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.audio.eq",
                        icon = Icons.Filled.GraphicEq,
                        label = "31 段 EQ 编辑器",
                        sublabel = "未启用",
                        altSublabel = "已启用",
                        useAlt = state.eqEnabled,
                        chevron = true,
                        onClick = onEqEditor,
                    ),
                    MoreRowSpec.Custom(id = "more.audio.loudness.custom") {
                        LoudnessSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.section.custom") {
                        AudioSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.restore.custom") {
                        RestoreSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.multiband.custom") {
                        MultibandSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.expander.custom") {
                        ExpanderSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.air.custom") {
                        AirSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.headphone.custom") {
                        HeadphoneSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.channel.custom") {
                        ChannelSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.noise.custom") {
                        NoiseMixSection()
                    },
                ),
            )
            MoreSection.SONG -> {
                val song = state.song
                MoreRows(
                    listOf(
                        MoreRowSpec.Menu(
                            id = "more.song.favorite",
                            icon = Icons.Filled.FavoriteBorder,
                            label = "收藏",
                            altIcon = Icons.Filled.Favorite,
                            altLabel = "取消收藏",
                            useAlt = state.isFavorite,
                            enabled = state.hasMedia,
                            onClick = {
                                onIntent(PlayerIntent.ToggleFavorite(state.song))
                            },
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.download",
                            icon = Icons.Filled.Download,
                            label = "下载",
                            enabled = state.hasMedia,
                            onClick = {
                                onIntent(PlayerIntent.DownloadCurrent(state.song))
                                onDismiss()
                            },
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.playlist",
                            icon = Icons.Filled.PlaylistAdd,
                            label = "加入歌单",
                            enabled = state.hasMedia,
                            chevron = true,
                            onClick = onAddToPlaylist,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.crosssource",
                            icon = Icons.Filled.SwapHoriz,
                            label = "换源",
                            sublabel = state.actualSource
                                ?.takeIf { it != song?.source }
                                ?.let { "当前实际来源 ${it.label} · 点选其他平台版本" }
                                ?: "其他平台同名同歌手版本",
                            enabled = state.hasMedia,
                            chevron = true,
                            visible = onCrossSource != null,
                            onClick = { onCrossSource?.invoke() },
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.poster",
                            icon = Icons.Filled.Image,
                            label = "歌词海报",
                            altSublabel = "暂无歌词，生成不了海报",
                            useAlt = state.lyric.lines.isEmpty(),
                            enabled = state.hasMedia && state.lyric.lines.isNotEmpty(),
                            onClick = onLyricPoster,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.video",
                            icon = Icons.Filled.Movie,
                            label = "歌词视频",
                            sublabel = "封面 + 歌词滚动的无声视频，可选片段",
                            altSublabel = "暂无歌词，生成不了视频",
                            useAlt = state.lyric.lines.isEmpty(),
                            enabled = state.hasMedia && state.lyric.lines.isNotEmpty(),
                            onClick = onLyricVideo,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.notes",
                            icon = Icons.Filled.NoteAlt,
                            label = "时间戳笔记",
                            sublabel = "在当前时间点记一句话，点按跳播",
                            enabled = state.song != null,
                            onClick = onSongNotes,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.story",
                            icon = Icons.Filled.AutoStories,
                            label = "歌曲故事卡",
                            sublabel = "封面 / 歌词句 / 你的收听数据生成分享图",
                            enabled = state.song != null,
                            onClick = onSongStory,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.share",
                            icon = Icons.Filled.Share,
                            label = "分享",
                            enabled = state.hasMedia,
                            onClick = onShare,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.artist",
                            icon = Icons.Filled.Person,
                            label = "查看歌手",
                            sublabel = song?.artist,
                            enabled = song != null &&
                                (!song.artistId.isNullOrBlank() || song.artist.isNotBlank()),
                            onClick = onOpenArtist,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.album",
                            icon = Icons.Filled.Album,
                            label = "查看专辑",
                            sublabel = song?.album,
                            enabled = song != null &&
                                (!song.albumId.isNullOrBlank() || !song.album.isNullOrBlank()),
                            onClick = onOpenAlbum,
                        ),
                        // 当前和弦：本地短时色度实时估计，判不了如实未识别；
                        // 点按进歌曲信息看节拍/调性/和弦全貌
                        MoreRowSpec.Menu(
                            id = "more.song.chord",
                            icon = Icons.Filled.MusicNote,
                            label = "当前和弦",
                            sublabel = state.chordSummary
                                ?: "未识别（播放中实时估计）",
                            onClick = onInfo,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.info",
                            icon = Icons.Filled.Info,
                            label = "歌曲信息",
                            onClick = onInfo,
                        ),
                    ),
                )
            }
            MoreSection.DISPLAY -> MoreRows(
                listOf(
                    MoreRowSpec.Custom(id = "more.display.cover.custom") {
                        Text(
                            text = "封面形态",
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.onBackgroundVariant,
                            modifier = Modifier.padding(start = 8.dp, top = 8.dp),
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CoverStyle.entries.forEach { style ->
                                CapsuleChip(
                                    selected = coverStyle == style,
                                    onClick = { onCoverStyleChange(style) },
                                    label = { Text(style.label) },
                                )
                            }
                        }
                    },
                    MoreRowSpec.Custom(id = "more.display.spectrum.custom") {
                        Text(
                            text = "频谱样式",
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.onBackgroundVariant,
                            modifier = Modifier.padding(start = 8.dp, top = 16.dp),
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SpectrumStyle.entries.forEach { style ->
                                CapsuleChip(
                                    selected = spectrumStyle == style,
                                    onClick = { onSpectrumStyleChange(style) },
                                    label = { Text(style.label) },
                                )
                            }
                        }
                    },
                    MoreRowSpec.Switch(
                        id = "more.display.spectrum.switch",
                        label = "频谱显示",
                        checked = showSpectrum,
                        onCheckedChange = onShowSpectrumChange,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.display.fluid",
                        icon = Icons.Filled.GraphicEq,
                        label = "全屏流体可视化",
                        sublabel = "频谱驱动粒子流场 · 点播放页频谱也可进 · 点按退出",
                        onClick = onFluidVisualizer,
                    ),
                    MoreRowSpec.Switch(
                        id = "more.display.lyrics.switch",
                        label = "歌词模式",
                        sublabel = "点封面也可进歌词，点歌词区唤回控制",
                        checked = showLyrics,
                        onCheckedChange = onShowLyricsChange,
                    ),
                    MoreRowSpec.Switch(
                        id = "more.display.animation.switch",
                        label = "歌词动画",
                        sublabel = "逐字上色 / 焦点模糊",
                        checked = lyricAnimationEnabled,
                        onCheckedChange = onLyricAnimationChange,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.display.lyricsettings",
                        icon = Icons.Filled.Lyrics,
                        label = "歌词显示设置",
                        sublabel = "内容与交互 / 字号排版 / 当前行位置 / " +
                            "歌词动效 / 顺序启用 / 时间偏移",
                        chevron = true,
                        onClick = onOpenLyricSettings,
                    ),
                    MoreRowSpec.Custom(id = "more.display.offset.custom") {
                        LyricOffsetSection()
                    },
                ),
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** 系统音量弹窗：AudioManager STREAM_MUSIC，真功能 */
