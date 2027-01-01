package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.components.PlayerSheet
import com.yieyu.feature.player.components.SheetHeader
import com.yieyu.feature.player.AirSection
import com.yieyu.feature.player.AudioSection
import com.yieyu.feature.player.ChannelSection
import com.yieyu.feature.player.ExpanderSection
import com.yieyu.feature.player.HeadphoneSection
import com.yieyu.feature.player.LoudnessSection
import com.yieyu.feature.player.LyricOffsetSection
import com.yieyu.feature.player.MultibandSection
import com.yieyu.feature.player.NoiseMixSection
import com.yieyu.feature.player.PlaybackToolsSection
import com.yieyu.feature.player.PlayerIntent
import com.yieyu.feature.player.PlayerUiState
import com.yieyu.feature.player.PodcastSection
import com.yieyu.feature.player.RestoreSection
import com.yieyu.feature.player.ReverseSection
import com.yieyu.feature.player.icon

/** 「更多」分层面板：第一层只列 播放/音效/歌曲/显示 四个板块 + 两个直达项，点板块进小板块（返回箭头回第一层），
 * 每层项数克制，不再一页堆全部。 */
@OptIn(ExperimentalLayoutApi::class)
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
    var detailName by rememberSaveable(section) { mutableStateOf<String?>(null) }
    val detail = MoreDetail.entries.firstOrNull { it.name == detailName }
    fun openDetail(target: MoreDetail) { detailName = target.name }
    PlayerSheet(onDismiss = onDismiss) {
        SheetHeader(
            title = detail?.title ?: section.title,
            onBack = detail?.let { { detailName = null } }
                ?: section.takeUnless { it == MoreSection.ROOT }
                    ?.let { { onSectionChange(MoreSection.ROOT) } },
            onClose = onDismiss,
        )
        when {
            detail != null -> when (detail) {
                MoreDetail.SPEED -> PlaybackToolsSection(state, onIntent, "speed")
                MoreDetail.PITCH -> PlaybackToolsSection(state, onIntent, "pitch")
                MoreDetail.CROSSFADE -> PlaybackToolsSection(state, onIntent, "crossfade")
                MoreDetail.GAPLESS -> PlaybackToolsSection(state, onIntent, "gapless")
                MoreDetail.SLEEP -> PlaybackToolsSection(state, onIntent, "sleep")
                MoreDetail.AB_LOOP -> PlaybackToolsSection(state, onIntent, "ab")
                MoreDetail.PODCAST -> PodcastSection(state, positionFlow, onIntent)
                MoreDetail.REVERSE -> ReverseSection(state, positionFlow, onIntent)
                MoreDetail.LOUDNESS -> LoudnessSection(state, onIntent)
                MoreDetail.GAIN -> AudioSection(state, onIntent, "gain")
                MoreDetail.VINYL -> AudioSection(state, onIntent, "vinyl")
                MoreDetail.EQ_PRESET -> AudioSection(state, onIntent, "eq")
                MoreDetail.VOCAL -> AudioSection(state, onIntent, "vocal")
                MoreDetail.REVERB -> AudioSection(state, onIntent, "reverb")
                MoreDetail.HIRES -> AudioSection(state, onIntent, "hires")
                MoreDetail.HRTF -> AudioSection(state, onIntent, "hrtf")
                MoreDetail.SURROUND -> AudioSection(state, onIntent, "surround")
                MoreDetail.ORBIT -> AudioSection(state, onIntent, "orbit")
                MoreDetail.RESTORE -> RestoreSection(state, onIntent)
                MoreDetail.MULTIBAND -> MultibandSection(state, onIntent)
                MoreDetail.EXPANDER -> ExpanderSection(state, onIntent)
                MoreDetail.AIR -> AirSection(state, onIntent)
                MoreDetail.HEADPHONE -> HeadphoneSection(state, onIntent)
                MoreDetail.CHANNEL -> ChannelSection(state, onIntent)
                MoreDetail.NOISE -> NoiseMixSection()
                MoreDetail.COVER -> {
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
                }
                MoreDetail.SPECTRUM -> {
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
                    MoreRows(listOf(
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
                    ))
                }
                MoreDetail.LYRIC_SWITCHES -> MoreRows(listOf(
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
                        sublabel = "内容与交互 / 字号排版 / 当前行位置 / 歌词动效 / 时间偏移",
                        chevron = true,
                        onClick = onOpenLyricSettings,
                    ),
                ))
                MoreDetail.LYRIC_OFFSET -> LyricOffsetSection()
            }
            section == MoreSection.ROOT -> MoreRows(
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
            section == MoreSection.PLAYBACK -> MoreRows(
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
                    detailMenu(id = "more.playback.speed", "倍速", "保调倍速", MoreDetail.SPEED, ::openDetail),
                    detailMenu(id = "more.playback.pitch", "变调", "升降 key / 高质量变速变调", MoreDetail.PITCH, ::openDetail),
                    detailMenu(id = "more.playback.crossfade", "切歌淡入淡出", "曲尾淡出下一首淡入", MoreDetail.CROSSFADE, ::openDetail),
                    detailMenu(id = "more.playback.gapless", "无缝与静音裁剪", "预缓冲 / 首尾静音", MoreDetail.GAPLESS, ::openDetail),
                    detailMenu(id = "more.playback.sleep", "定时关闭", "分钟定时 / 播完本曲", MoreDetail.SLEEP, ::openDetail),
                    detailMenu(id = "more.playback.ab", "A-B 循环", "设点循环一段", MoreDetail.AB_LOOP, ::openDetail),
                    detailMenu(id = "more.playback.podcast", "播客 / 有声书", "跳过静音 / 章节书签", MoreDetail.PODCAST, ::openDetail),
                    detailMenu(id = "more.playback.reverse", "倒放", "整曲倒着放", MoreDetail.REVERSE, ::openDetail),
                ),
            )
            section == MoreSection.AUDIO -> MoreRows(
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
                    detailMenu(id = "more.audio.loudness", "响度均衡", "各曲音量拉齐", MoreDetail.LOUDNESS, ::openDetail),
                    detailMenu(id = "more.audio.gain", "主增益", "整体音量增益", MoreDetail.GAIN, ::openDetail),
                    detailMenu(id = "more.audio.vinyl", "味精 · 黑胶/胆机", "谐波颗粒抖晃", MoreDetail.VINYL, ::openDetail),
                    detailMenu(id = "more.audio.eqpreset", "31 段均衡预设", "曲线预设与自存曲线", MoreDetail.EQ_PRESET, ::openDetail),
                    detailMenu(id = "more.audio.vocal", "人声", "原唱 / 伴奏 / 人声增强", MoreDetail.VOCAL, ::openDetail),
                    detailMenu(id = "more.audio.reverb", "混响", "房间 IR / 原声与效果音量", MoreDetail.REVERB, ::openDetail),
                    detailMenu(id = "more.audio.hires", "升频输出", "Hi-Res 重采样", MoreDetail.HIRES, ::openDetail),
                    detailMenu(id = "more.audio.hrtf", "头追空间音频", "HRTF 双耳渲染", MoreDetail.HRTF, ::openDetail),
                    detailMenu(id = "more.audio.surround", "环绕声", "声场加宽 / 沉浸 / 旋转", MoreDetail.SURROUND, ::openDetail),
                    detailMenu(id = "more.audio.orbit", "8D 旋转", "绕头一圈", MoreDetail.ORBIT, ::openDetail),
                    detailMenu(id = "more.audio.restore", "去削波与降噪", "修复类处理", MoreDetail.RESTORE, ::openDetail),
                    detailMenu(id = "more.audio.multiband", "多段压缩", "分频段动态", MoreDetail.MULTIBAND, ::openDetail),
                    detailMenu(id = "more.audio.expander", "动态范围扩展", "压底噪 / 恢复冲击", MoreDetail.EXPANDER, ::openDetail),
                    detailMenu(id = "more.audio.air", "空气感", "高频空气", MoreDetail.AIR, ::openDetail),
                    detailMenu(id = "more.audio.headphone", "耳机", "耳机校正与模式", MoreDetail.HEADPHONE, ::openDetail),
                    detailMenu(id = "more.audio.channel", "声道与平衡", "左右平衡 / 单耳", MoreDetail.CHANNEL, ::openDetail),
                    detailMenu(id = "more.audio.noise", "环境混音", "雨声等环境声", MoreDetail.NOISE, ::openDetail),
                ),
            )
            section == MoreSection.SONG -> {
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
            section == MoreSection.DISPLAY -> MoreRows(
                listOf(
                    detailMenu(id = "more.display.cover", "封面形态", "黑胶 / 方形等形态", MoreDetail.COVER, ::openDetail),
                    detailMenu(id = "more.display.spectrum", "频谱", "样式 / 显示 / 全屏流体", MoreDetail.SPECTRUM, ::openDetail),
                    detailMenu(id = "more.display.lyrics", "歌词显示", "歌词模式 / 动画 / 显示设置", MoreDetail.LYRIC_SWITCHES, ::openDetail),
                    detailMenu(id = "more.display.offset", "歌词时间偏移", "逐歌校准偏移", MoreDetail.LYRIC_OFFSET, ::openDetail),
                ),
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}


private fun detailMenu(
    id: String,
    label: String,
    sublabel: String,
    detail: MoreDetail,
    openDetail: (MoreDetail) -> Unit,
): MoreRowSpec = MoreRowSpec.Menu(
    id = id,
    icon = Icons.Filled.GraphicEq,
    label = label,
    sublabel = sublabel,
    chevron = true,
    onClick = { openDetail(detail) },
)
