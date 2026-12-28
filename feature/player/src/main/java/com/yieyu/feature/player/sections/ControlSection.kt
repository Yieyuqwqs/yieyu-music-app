package com.yieyu.feature.player.sections

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.PlayMode
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.formatDuration
import kotlin.math.abs
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect

@Composable
internal fun ProgressSection(
    durationMs: Long,
    songKey: String?,
    hasMedia: Boolean,
    positionState: androidx.compose.runtime.State<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    onIntent: (PlayerIntent) -> Unit,
    onInteraction: () -> Unit = {},
) {
    val tokens = LocalYieYuTokens.current
    val duration = durationMs.coerceAtLeast(1L)
    // 单一时钟帧级位置，与歌词高亮同一源，不再各插值各的
    val smoothPositionMs = positionState.value
    // 拖进度本地状态：拖动中不派发 intent、不被 tick 回弹，松手才 seek
    var dragMs by remember(songKey) { mutableStateOf<Long?>(null) }
    val displayMs = (dragMs ?: smoothPositionMs).coerceIn(0L, duration)

    // 拖动时间气泡：跟手显示目标时间，松手消失。overlay 浮在进度条上方不占布局高（旧版常驻预留 28dp
    // 空槽挤压封面锚点）：按真实高度测量、汇报高度 0、向上贴齐放置
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(
                    constraints.copy(
                        minHeight = 0,
                        maxHeight = androidx.compose.ui.unit.Constraints.Infinity,
                    ),
                )
                layout(placeable.width, 0) {
                    placeable.place(0, -placeable.height)
                }
            },
        contentAlignment = Alignment.BottomStart,
    ) {
        dragMs?.let {
            val bubbleFraction = (displayMs.toFloat() / duration.toFloat())
                .coerceIn(0f, 1f)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .offset(
                            x = (maxWidth * bubbleFraction - 28.dp)
                                .coerceIn(0.dp, (maxWidth - 56.dp).coerceAtLeast(0.dp)),
                        )
                        .width(56.dp)
                        .clip(YieYuShapes.small)
                        .background(tokens.accent)
                        .padding(vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = formatDuration(displayMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onAccent,
                    )
                }
            }
        }
    }
    ThinProgressSlider(
        fraction = displayMs.toFloat() / duration.toFloat(),
        waveformFlow = waveformFlow,
        enabled = hasMedia && durationMs > 0L,
        onScrub = { fraction ->
            dragMs = (fraction * duration).toLong()
            onInteraction()
        },
        onScrubFinished = {
            dragMs?.let { onIntent(PlayerIntent.SeekCommit(it)) }
            dragMs = null
        },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = formatDuration(displayMs),
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
        Text(
            text = formatDuration(durationMs),
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
    }
}

/** 细轨滑杆：触控区 48dp 高、轨 4dp；点按即跳、拖动跟手（胶囊滑杆 30dp 轨太粗） */
@Composable
internal fun ThinProgressSlider(
    fraction: Float,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    enabled: Boolean,
    onScrub: (Float) -> Unit,
    onScrubFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYieYuTokens.current
    val clamped = fraction.coerceIn(0f, 1f)
    val currentOnScrub by rememberUpdatedState(onScrub)
    val currentOnFinished by rememberUpdatedState(onScrubFinished)
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = clamped,
                    range = 0f..1f,
                )
                enabled.takeIf { it }?.let {
                    setProgress { target ->
                        currentOnScrub(target.coerceIn(0f, 1f))
                        currentOnFinished()
                        true
                    }
                }
            }
            .pointerInput(enabled) {
                enabled.takeIf { it } ?: return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    fun update(x: Float) {
                        currentOnScrub(
                            (x / size.width.toFloat()).coerceIn(0f, 1f),
                        )
                    }
                    update(down.position.x)
                    down.consume()
                    var pointer = down
                    var pressed = true
                    while (pressed) {
                        val event = awaitPointerEvent()
                        val change = event.changes
                            .firstOrNull { it.id == pointer.id }
                            ?: event.changes.firstOrNull()
                            ?: break
                        pressed = change.pressed
                        pressed.takeUnless { it }?.let { change.consume() }
                        pressed.takeIf { it }?.let {
                            change.positionChange().takeIf { it != Offset.Zero }
                                ?.let { update(change.position.x) }
                            change.consume()
                            pointer = change
                        }
                    }
                    currentOnFinished()
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val alpha = listOf(0.4f, 1f)[enabled.compareTo(false)]
        // 波形渲染（叶子收集独立流，1Hz 更新不重组整页）：已播强调色、未播淡色、未知桶细线占位（不假波形）、真静音小高度；
        // 无波形/全未知回退细轨。
        val waveform by waveformFlow.collectAsStateWithLifecycle()
        val peaks = waveform.peaks
        peaks.takeIf { it.isNotEmpty() && it.any { peak -> peak >= 0f } }
            ?.let {
            Canvas(Modifier.fillMaxWidth().height(36.dp)) {
                val barCount = peaks.size
                val step = size.width / barCount
                val barWidth = (step * 0.55f).coerceAtLeast(1f)
                for (i in peaks.indices) {
                    val peak = peaks[i]
                    val played = (i + 0.5f) / barCount <= clamped
                    val color = listOf(
                        tokens.onBackground.copy(alpha = 0.35f * alpha),
                        tokens.accent.copy(alpha = alpha),
                    )[played.compareTo(false)]
                    // 未知桶细线占位，真值按高度比例
                    val h = peak.takeIf { it < 0f }?.let { 2f }
                        ?: (peak.coerceIn(0f, 1f) * size.height)
                            .coerceAtLeast(3f)
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(i * step, (size.height - h) / 2f),
                        size = androidx.compose.ui.geometry.Size(barWidth, h),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(
                            barWidth / 2f, barWidth / 2f,
                        ),
                    )
                }
            }
        } ?: Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(tokens.onBackground.copy(alpha = 0.25f * alpha)),
        )
        peaks.takeIf { it.isEmpty() || it.none { peak -> peak >= 0f } }
            ?.let {
            Box(
                modifier = Modifier
                    .width((maxWidth * clamped).coerceAtLeast(4.dp))
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(tokens.accent.copy(alpha = alpha)),
            )
        }
        Box(
            modifier = Modifier
                .offset(
                    x = (maxWidth * clamped - 6.dp)
                        .coerceIn(0.dp, (maxWidth - 12.dp).coerceAtLeast(0.dp)),
                )
                .size(12.dp)
                .clip(CircleShape)
                .background(tokens.accent.copy(alpha = alpha))
                .border(1.dp, tokens.onBackground.copy(alpha = 0.35f), CircleShape),
        )
    }
}

/** 主控制行：收藏 / 上一首 / 播放暂停（强调色大图标无底）/ 下一首 / 队列 */
@Composable
internal fun MainControlRow(
    song: Song?,
    hasMedia: Boolean,
    hasNext: Boolean,
    hasPrevious: Boolean,
    isBuffering: Boolean,
    isFavorite: Boolean,
    playWhenReady: Boolean,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.ToggleFavorite(song))
            },
            enabled = hasMedia,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = listOf(
                    Icons.Filled.FavoriteBorder, Icons.Filled.Favorite,
                )[isFavorite.compareTo(false)],
                contentDescription = listOf("收藏", "取消收藏")
                    [isFavorite.compareTo(false)],
                tint = when {
                    !hasMedia -> tokens.onBackground.copy(alpha = 0.35f)
                    isFavorite -> Color(0xFFFF6B8A)
                    else -> tokens.onBackground
                },
                modifier = Modifier.size(28.dp),
            )
        }
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.Previous)
            },
            enabled = hasPrevious,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipPrevious,
                contentDescription = "上一首",
                tint = tokens.onBackground.copy(
                    alpha = listOf(0.35f, 1f)[hasPrevious.compareTo(false)],
                ),
                modifier = Modifier.size(36.dp),
            )
        }
        IconButton(
            onClick = { onIntent(PlayerIntent.TogglePlay) },
            enabled = hasMedia,
            modifier = Modifier.size(72.dp),
        ) {
            isBuffering.takeIf { it }?.let {
                // 缓冲中 spinner 占播放键（仍可点暂停）
                BufferingSpinner(color = tokens.accent, size = 36.dp)
            } ?: Icon(
                imageVector = listOf(
                    Icons.Filled.PlayArrow, Icons.Filled.Pause,
                )[playWhenReady.compareTo(false)],
                contentDescription = listOf("播放", "暂停")
                    [playWhenReady.compareTo(false)],
                tint = tokens.accent.copy(
                    alpha = listOf(0.35f, 1f)[hasMedia.compareTo(false)],
                ),
                modifier = Modifier.size(52.dp),
            )
        }
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.Next)
            },
            enabled = hasNext,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipNext,
                contentDescription = "下一首",
                tint = tokens.onBackground.copy(
                    alpha = listOf(0.35f, 1f)[hasNext.compareTo(false)],
                ),
                modifier = Modifier.size(36.dp),
            )
        }
        IconButton(onClick = onOpenQueue, modifier = Modifier.size(56.dp)) {
            Icon(
                imageVector = Icons.Filled.QueueMusic,
                contentDescription = "播放队列",
                tint = tokens.onBackground,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

/** 次控制行：音质 / 音量 / 加入歌单 / 下载 / 循环模式 / 更多 */
@Composable
internal fun SecondaryControlRow(
    actualQuality: AudioQuality?,
    quality: AudioQuality,
    isQualitySwitching: Boolean,
    hasMedia: Boolean,
    playMode: PlayMode,
    onQuality: () -> Unit,
    onVolume: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onDownload: () -> Unit,
    onCyclePlayMode: () -> Unit,
    onMore: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SecondaryButton(
            icon = Icons.Filled.HighQuality,
            label = isQualitySwitching.takeIf { it }?.let { "切换中" }
                ?: qualityShortLabel(actualQuality ?: quality),
            contentDescription = "音质：${quality.label}，点按选择",
            onClick = onQuality,
        )
        SecondaryButton(
            icon = Icons.Filled.VolumeUp,
            label = "音量",
            contentDescription = "系统音量",
            onClick = onVolume,
        )
        SecondaryButton(
            icon = Icons.Filled.PlaylistAdd,
            label = "加歌单",
            contentDescription = "加入歌单",
            enabled = hasMedia,
            onClick = onAddToPlaylist,
        )
        SecondaryButton(
            icon = Icons.Filled.Download,
            label = "下载",
            contentDescription = "下载这首歌",
            enabled = hasMedia,
            onClick = onDownload,
        )
        SecondaryButton(
            icon = playMode.icon(),
            label = playMode.label,
            contentDescription = "播放模式：${playMode.label}，点按切换",
            tint = tokens.accent,
            onClick = onCyclePlayMode,
        )
        SecondaryButton(
            icon = Icons.Filled.MoreHoriz,
            label = "更多",
            contentDescription = "更多",
            onClick = onMore,
        )
    }
}

@Composable
internal fun SecondaryButton(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    val tokens = LocalYieYuTokens.current
    val color = (tint ?: tokens.onBackground).copy(
        alpha = listOf(0.35f, 1f)[enabled.compareTo(false)],
    )
    Column(
        modifier = Modifier
            .size(width = 56.dp, height = PlayerLayoutSpec.SECONDARY_ROW_DP.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = color,
            modifier = Modifier.size(26.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1,
        )
    }
}

/** 音质小字：无损档统一写「无损」，其余写码率（对齐截图 HQ 下的「无损」） */
internal fun qualityShortLabel(quality: AudioQuality): String = when (quality) {
    AudioQuality.STANDARD -> "128k"
    AudioQuality.HIGH -> "320k"
    AudioQuality.FLAC, AudioQuality.FLAC_24BIT, AudioQuality.MASTER -> "无损"
}

/** 播放错误人话表：标记组 -> 给用户看的话，顺序即优先级（已跳过/音质/恢复这类场景话先于
 * 通用分类）。原文可能带直链、通道明细、异常类名，一律不回显——只认标记、只出表内文案；
 * 没命中任何标记也只给一句兜底人话，绝不把原文透传到界面。 */
internal val PLAYBACK_ERROR_HUMAN_TABLE: List<Pair<List<String>, String>> = listOf(
    listOf("已跳过") to "这首没播成，已跳到下一首",
    listOf("音质切换") to "音质切换没成功",
    listOf("恢复播放") to "上次的播放没恢复上",
    listOf("加密") to "拿到的是加密音频，这首暂时播不出，换低一档音质再试",
    listOf("试听") to "这首只有试听片段，完整版暂时拿不到",
    listOf("vip", "付费", "会员") to "这首需要会员才能播",
    listOf("版权", "下架", "地区", "copyright", "region") to
        "这首受版权或地区限制，暂时播不了",
    listOf(
        "过于频繁", "请求频繁", "请求过快", "稍后再试", "冷却中",
        "429", "too many requests", "rate limit",
    ) to "请求太频繁了，稍等一会儿再试",
    listOf(
        "403", "401", "卡密", "鉴权", "未授权", "不支持匿名",
        "unauthorized", "forbidden",
    ) to "解析服务没通过验证，检查设置里的解析配置",
    listOf(
        "timeout", "timed out", "超时", "unknownhost",
        "unable to resolve host", "网络", "连接失败", "connection",
        "ssl", "握手", "socket", "unreachable", "断网",
    ) to "网络不太顺畅，检查网络后重试",
    listOf(
        "decoding", "decoder", "解码", "unsupported", "格式不支持",
        "parsing", "extractor",
    ) to "这首的音频格式暂时播不了",
    listOf(
        "404", "not found", "不存在", "找不到", "取不到",
        "没有可用", "无可用", "占位音频", "没有直链", "无直链",
    ) to "没找到这首的播放地址",
)

/** 播放错误原文 -> 人话；无错误（null/空白）返回 null，界面据此不占错误行。 */
internal fun playbackErrorHumanText(raw: String?): String? =
    raw?.takeIf { it.isNotBlank() }?.let { text ->
        val lower = text.lowercase()
        PLAYBACK_ERROR_HUMAN_TABLE
            .firstOrNull { (markers, _) -> markers.any { it in lower } }
            ?.second ?: "这首没播成"
    }

/** 状态行固定高度槽：播放错误/歌词失败/播放工具状态三选一，出现与消失都不改变布局尺寸（不挤压封面、不抖）。 */
@Composable
internal fun PlaybackFeatureStatus(speed: Float,
    pitchSemitones: Int,
    sleepAfterCurrent: Boolean,
    sleepRemainingMs: Long?,
    abLoopA: Long?,
    abLoopB: Long?) {
    val tokens = LocalYieYuTokens.current
    val parts = buildList {
        speed.takeIf { kotlin.math.abs(it - 1f) > 0.01f }?.let {
            add(String.format(java.util.Locale.US, "%.2fx", it))
        }
        pitchSemitones.takeIf { it != 0 }?.let { semi ->
            add(
                listOf("", "+")[(semi > 0).compareTo(false)] +
                    semi + " 半音",
            )
        }
        when {
            sleepAfterCurrent -> add("播完本曲停")
            sleepRemainingMs != null -> add(
                "定时 " + formatDuration(sleepRemainingMs),
            )
        }
        abLoopA?.let { loopA ->
            add(
                abLoopB?.let { loopB ->
                    "A-B " + formatDuration(loopA) +
                        "-" + formatDuration(loopB)
                } ?: ("A=" + formatDuration(loopA)),
            )
        }
    }
    parts.takeIf { it.isEmpty() }?.let { return }
    Text(
        text = parts.joinToString(" · "),
        style = MaterialTheme.typography.labelSmall,
        color = tokens.onBackgroundVariant,
        textAlign = TextAlign.Center,
    )
}

/** 播放页底部面板外壳：玻璃面 + 可滚动内容（与 SongActionsSheet 同一视觉） */
@OptIn(ExperimentalMaterial3Api::class)
