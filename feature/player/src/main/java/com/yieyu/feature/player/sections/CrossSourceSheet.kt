package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.Song
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.components.MenuRow
import com.yieyu.feature.player.components.PlayerSheet
import com.yieyu.feature.player.components.SheetHeader

/** 手动换源候选面板：展开才去其他平台搜同曲，候选带置信标注；没匹配到/搜索失败如实呈现。点选原地替换当前曲保队
 * 列保进度。 */
@Composable
internal fun CrossSourceSheet(
    song: Song,
    actualSource: com.yieyu.core.domain.repository.MusicPlatform?,
    onLoad: suspend () -> List<com.yieyu.core.domain.util.CrossSourceCandidate>,
    onPick: (com.yieyu.core.domain.util.CrossSourceCandidate) -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    var result by remember(song.source, song.id) {
        mutableStateOf<Result<List<com.yieyu.core.domain.util.CrossSourceCandidate>>?>(null)
    }
    var retry by remember(song.source, song.id) { mutableStateOf(0) }
    LaunchedEffect(retry) {
        result.takeIf { it == null }?.let {
            result = try {
                Result.success(onLoad())
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    PlayerSheet(onDismiss = onDismiss) {
        SheetHeader(title = "换源", onClose = onDismiss)
        Text(
            text = "「${song.title}」原平台 ${song.source.label}" +
                (actualSource?.takeIf { it != song.source }
                    ?.let { "，当前实际来源 ${it.label}" } ?: "") +
                "。点选后以该平台版本继续播，进度保留。",
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
        val current = result
        when {
            current == null -> Text(
                text = "正在其他平台找同名同歌手的版本…",
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
            )
            current.isFailure -> {
                Text(
                    text = "换源查找失败：${current.exceptionOrNull()?.message ?: "网络错误"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                )
                MenuRow(
                    icon = Icons.Filled.SwapHoriz,
                    label = "重试",
                    onClick = {
                        result = null
                        retry++
                    },
                )
            }
            current.getOrThrow().isEmpty() -> Text(
                text = "其他平台没匹配到同名同歌手、时长接近的版本。" +
                    "同名异曲和 Live/Remix 等不同版本不会列进来，免得换错歌。",
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
            )
            else -> current.getOrThrow().forEach { candidate ->
                MenuRow(
                    icon = Icons.Filled.MusicNote,
                    label = candidate.song.source.label,
                    sublabel = "${candidate.song.title} — " +
                        candidate.song.artist.ifBlank { "未知歌手" } +
                        " · ${candidate.assessment.label}",
                    onClick = { onPick(candidate) },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

