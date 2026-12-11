package com.yieyu.core.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPart
import com.yieyu.core.domain.util.CrossSourceCandidate
import com.yieyu.core.domain.model.downloadQualityNote
import com.yieyu.core.domain.model.downloadQualityOptions

/**
 * 歌曲操作菜单（长按 / ⋯ 打开）：全 App 共用一份，各列表只传自己能做的动作。
 *
 * 约定：
 * - 回调为 null 的项不显示（不给假入口，点了没反应比没有更糟）；
 * - 点任意一项先关菜单再执行动作（查看歌手/专辑要导航，菜单不能留在新页面上）；
 * - 「下载」是两级：先在本菜单内展开音质小板块，选完音质才真正下载。
 *   可选档位与平台标注来自 domain 的 downloadQualityOptions（以解析服务
 *   实际支持为准）；取不到直链的平台明说无法下载，不给假档位。
 *   [downloadQuality] 是上次选择（与设置页下载音质同一份记忆），默认高亮它；
 * - 「选择分P」同为两级（哔哩多P视频）：展开时才拉分P列表
 *   （[onLoadParts]），点一P以全部分P为队列从该P开始播
 *   （[onPlayPart]）；单P/拉取失败都如实呈现，不给假列表；
 * - 「换源」同为两级（跨平台同曲）：展开时才去其他平台搜同曲
 *   （[onLoadCrossSource]），候选带置信标注（高/中置信、时长差、
 *   未校验项），点选以该平台版本播放（[onPlayCrossSource]）；
 *   没匹配到/搜索失败都如实呈现，不给假候选；
 * - core/ui 不引图标库（见 [CoverImage]），所以是纯文字行，行高 ≥52dp 好点。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SongActionsSheet(
    song: Song,
    isFavorite: Boolean,
    onDismiss: () -> Unit,
    onPlayNext: (() -> Unit)?,
    onEnqueue: (() -> Unit)?,
    onToggleFavorite: (() -> Unit)?,
    /** 选完音质才回调；null 表示这个列表不提供下载 */
    onDownload: ((AudioQuality) -> Unit)?,
    /** 上次选择的下载音质（= 设置页下载音质），音质板块默认高亮它 */
    downloadQuality: AudioQuality? = null,
    onOpenArtist: (() -> Unit)?,
    onOpenAlbum: (() -> Unit)?,
    /** 列表专属的移除动作（如最近播放的「从最近播放移除」）；null 不显示 */
    onRemove: (() -> Unit)? = null,
    removeLabel: String = "移除",
    /** 拉分P列表（哔哩多P）；与 [onPlayPart] 都非 null 才显示「选择分P」 */
    onLoadParts: (suspend () -> List<SongPart>)? = null,
    /** 点选一P：该P + 全部分P（调用方以全部分P为队列从该P播） */
    onPlayPart: ((SongPart, List<SongPart>) -> Unit)? = null,
    /** 拉跨平台同曲候选；与 [onPlayCrossSource] 都非 null 才显示「换源」 */
    onLoadCrossSource: (suspend () -> List<CrossSourceCandidate>)? = null,
    /** 点选候选：以该平台版本播放（当前曲则原地替换保队列保进度） */
    onPlayCrossSource: ((CrossSourceCandidate) -> Unit)? = null,
) {
    val haptics = LocalHapticFeedback.current
    // 换一首歌打开菜单时回到第一级，不停留在上一首的音质/分P/换源板块
    var showQuality by remember(song.source, song.id) { mutableStateOf(false) }
    var showParts by remember(song.source, song.id) { mutableStateOf(false) }
    var showCrossSource by remember(song.source, song.id) { mutableStateOf(false) }
    // 分P板块状态：null=未拉/拉取中，Result 区分失败与空（单P）
    var partsResult by remember(song.source, song.id) {
        mutableStateOf<Result<List<SongPart>>?>(null)
    }
    var partsRetry by remember(song.source, song.id) { mutableStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(showParts, partsRetry) {
        if (showParts && onLoadParts != null && partsResult == null) {
            partsResult = try {
                Result.success(onLoadParts())
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    // 换源板块状态：与分P同构（null=未拉/拉取中）
    var crossResult by remember(song.source, song.id) {
        mutableStateOf<Result<List<CrossSourceCandidate>>?>(null)
    }
    var crossRetry by remember(song.source, song.id) { mutableStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(showCrossSource, crossRetry) {
        if (showCrossSource && onLoadCrossSource != null && crossResult == null) {
            crossResult = try {
                Result.success(onLoadCrossSource())
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        // 容器透明，玻璃面自己成形；底部菜单是独立窗口，
        // 背景采样坐标对不齐，GlassSurface 传 backdrop=false 加重底色
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        dragHandle = null,
    ) {
        GlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(
                topStart = 28.dp,
                topEnd = 28.dp,
            ),
            backdrop = false,
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 12.dp),
        ) {
            // 歌曲头：封面 + 歌名 + 歌手 · 专辑，让用户确认操作的是哪一首
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoverImage(
                    model = song.coverUrl,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = song.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = listOfNotNull(
                            song.artist.ifBlank { "未知歌手" },
                            song.album?.takeIf { it.isNotBlank() },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))

            @Composable
            fun actionRow(
                label: String,
                action: (() -> Unit)?,
                trailing: String? = null,
                destructive: Boolean = false,
            ) {
                if (action == null) return
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            action()
                        }
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (destructive) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.weight(1f),
                    )
                    if (trailing != null) {
                        Text(
                            text = trailing,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (showCrossSource && onLoadCrossSource != null && onPlayCrossSource != null) {
                // ---- 第二级：换源（跨平台同曲候选）----
                actionRow("‹ 换源", { showCrossSource = false }, trailing = song.source.label)
                val result = crossResult
                when {
                    result == null -> Text(
                        text = "正在其他平台找同名同歌手的版本…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    )
                    result.isFailure -> {
                        Text(
                            text = "换源查找失败：${result.exceptionOrNull()?.message ?: "网络错误"}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        )
                        actionRow("重试", {
                            crossResult = null
                            crossRetry++
                        })
                    }
                    result.getOrThrow().isEmpty() -> Text(
                        text = "其他平台没匹配到同名同歌手、时长接近的版本。" +
                            "同名异曲和 Live/Remix 等不同版本不会列进来，免得换错歌。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    )
                    else -> {
                        val candidates = result.getOrThrow()
                        Text(
                            text = "点选后以该平台版本播放，实际来源会如实标注",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                        )
                        androidx.compose.foundation.lazy.LazyColumn(
                            modifier = Modifier.heightIn(max = 420.dp),
                        ) {
                            items(candidates.size, key = { "${candidates[it].song.source.name}:${candidates[it].song.id}#$it" }) { index ->
                                val candidate = candidates[index]
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .clickable {
                                            haptics.performHapticFeedback(
                                                HapticFeedbackType.TextHandleMove,
                                            )
                                            onDismiss()
                                            onPlayCrossSource(candidate)
                                        }
                                        .padding(horizontal = 20.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = candidate.song.source.label,
                                            style = MaterialTheme.typography.bodyLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${candidate.song.title} — " +
                                                candidate.song.artist.ifBlank { "未知歌手" } +
                                                " · ${candidate.assessment.label}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (candidate.song.durationMs > 0) {
                                        Text(
                                            text = formatDuration(candidate.song.durationMs),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (showParts && onLoadParts != null && onPlayPart != null) {
                // ---- 第二级：选择分P（哔哩多P视频）----
                actionRow("‹ 选择分P", { showParts = false }, trailing = song.source.label)
                val result = partsResult
                when {
                    result == null -> Text(
                        text = "正在拉取分P列表…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    )
                    result.isFailure -> {
                        Text(
                            text = "分P列表拉取失败：${result.exceptionOrNull()?.message ?: "网络错误"}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        )
                        actionRow("重试", {
                            partsResult = null
                            partsRetry++
                        })
                    }
                    result.getOrThrow().size <= 1 -> Text(
                        text = "这个视频只有一P，直接点播就是它。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    )
                    else -> {
                        val parts = result.getOrThrow()
                        Text(
                            text = "共 ${parts.size} P，点一P从该P开始连播",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                        )
                        // 分P可达数百，列表限高滚动，不撑爆菜单
                        androidx.compose.foundation.lazy.LazyColumn(
                            modifier = Modifier.heightIn(max = 420.dp),
                        ) {
                            items(parts.size, key = { "${parts[it].song.id}#$it" }) { index ->
                                val part = parts[index]
                                val current = part.song.id == song.id
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 52.dp)
                                        .clickable {
                                            haptics.performHapticFeedback(
                                                HapticFeedbackType.TextHandleMove,
                                            )
                                            onDismiss()
                                            onPlayPart(part, parts)
                                        }
                                        .padding(horizontal = 20.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "P${part.page}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (current) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.width(52.dp),
                                    )
                                    Text(
                                        text = part.title,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (current) {
                                            FontWeight.SemiBold
                                        } else {
                                            FontWeight.Normal
                                        },
                                        color = if (current) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (part.durationMs > 0) {
                                        Text(
                                            text = formatDuration(part.durationMs),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (showQuality && onDownload != null) {
                // ---- 第二级：选择下载音质 ----
                actionRow("‹ 选择下载音质", { showQuality = false }, trailing = song.source.label)
                val platformNote = song.source.downloadQualityNote()
                if (platformNote != null) {
                    Text(
                        text = platformNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    )
                }
                val options = song.source.downloadQualityOptions()
                if (options.isEmpty()) {
                    Text(
                        text = "这首歌无法下载（见上方说明），收藏和加入歌单不受影响。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    )
                } else {
                    options.forEach { option ->
                        val selected = option.quality == downloadQuality
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clickable {
                                    haptics.performHapticFeedback(
                                        HapticFeedbackType.TextHandleMove,
                                    )
                                    onDismiss()
                                    onDownload(option.quality)
                                }
                                .padding(horizontal = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = option.quality.label,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = if (selected) {
                                        FontWeight.SemiBold
                                    } else {
                                        FontWeight.Normal
                                    },
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                )
                                option.note?.let { note ->
                                    Text(
                                        text = note,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (selected) {
                                Text(
                                    text = "上次选择 ✓",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                    Text(
                        text = "解析不到所选档位时自动降档，下载列表会显示实际档位；" +
                            "本次选择会记为之后的默认下载音质（与设置页同一份）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    )
                }
            } else {
                // ---- 第一级：歌曲动作 ----
                // 除下载（先展开音质板块）外，点任意一项先关菜单再执行
                fun dismissThen(action: (() -> Unit)?): (() -> Unit)? =
                    action?.let { { onDismiss(); it() } }

                actionRow("下一首播放", dismissThen(onPlayNext))
                actionRow("加入播放队列", dismissThen(onEnqueue))
                actionRow(
                    if (isFavorite) "取消收藏" else "收藏",
                    dismissThen(onToggleFavorite),
                )
                actionRow(
                    label = "下载",
                    action = onDownload?.let { { showQuality = true } },
                    trailing = downloadQuality?.let { "上次 ${it.label} ›" } ?: "›",
                )
                // 分P入口只给带分P能力的歌曲（哔哩），展开才拉列表
                actionRow(
                    label = "选择分P",
                    action = if (onLoadParts != null && onPlayPart != null) {
                        { showParts = true }
                    } else {
                        null
                    },
                    trailing = "›",
                )
                // 换源入口：本地文件没法跨平台匹配，调用方传 null 不显示
                actionRow(
                    label = "换源",
                    action = if (onLoadCrossSource != null && onPlayCrossSource != null) {
                        { showCrossSource = true }
                    } else {
                        null
                    },
                    trailing = "其他平台同曲 ›",
                )
                // 没名字也没 id 时入口是假的，不显示（与 ArtistAlbumText 的可点规则一致）
                actionRow(
                    "查看歌手",
                    dismissThen(
                        onOpenArtist?.takeIf {
                            !song.artistId.isNullOrBlank() || song.artist.isNotBlank()
                        },
                    ),
                )
                actionRow(
                    "查看专辑",
                    dismissThen(
                        onOpenAlbum?.takeIf {
                            !song.albumId.isNullOrBlank() || !song.album.isNullOrBlank()
                        },
                    ),
                )
                actionRow(removeLabel, dismissThen(onRemove), destructive = true)
            }
        }
        }
    }
}
