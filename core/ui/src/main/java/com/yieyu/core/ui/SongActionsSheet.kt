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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.Song

/**
 * 歌曲操作菜单（长按 / ⋯ 打开）：全 App 共用一份，各列表只传自己能做的动作。
 *
 * 约定：
 * - 回调为 null 的项不显示（不给假入口，点了没反应比没有更糟）；
 * - 点任意一项先关菜单再执行动作（查看歌手/专辑要导航，菜单不能留在新页面上）；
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
    onDownload: (() -> Unit)?,
    onOpenArtist: (() -> Unit)?,
    onOpenAlbum: (() -> Unit)?,
) {
    val haptics = LocalHapticFeedback.current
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
            fun actionRow(label: String, action: (() -> Unit)?) {
                if (action == null) return
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onDismiss()
                            action()
                        }
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = label, style = MaterialTheme.typography.bodyLarge)
                }
            }

            actionRow("下一首播放", onPlayNext)
            actionRow("加入播放队列", onEnqueue)
            actionRow(if (isFavorite) "取消收藏" else "收藏", onToggleFavorite)
            actionRow("下载", onDownload)
            // 没名字也没 id 时入口是假的，不显示（与 ArtistAlbumText 的可点规则一致）
            actionRow(
                "查看歌手",
                onOpenArtist?.takeIf {
                    !song.artistId.isNullOrBlank() || song.artist.isNotBlank()
                },
            )
            actionRow(
                "查看专辑",
                onOpenAlbum?.takeIf {
                    !song.albumId.isNullOrBlank() || !song.album.isNullOrBlank()
                },
            )
        }
        }
    }
}
