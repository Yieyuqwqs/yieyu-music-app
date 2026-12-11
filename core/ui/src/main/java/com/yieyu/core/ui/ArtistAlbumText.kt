package com.yieyu.core.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import com.yieyu.core.domain.model.Song

/**
 * 「歌手 · 专辑」一行，歌手名和专辑名分别可点进详情页。
 *
 * 可点规则：有 id 或有名字就能进（没 id 时详情页按名字降级搜）；
 * 名字也没有就不挂点击——点了没反应比不可点更糟。
 * [onOpenArtist]/[onOpenAlbum] 为 null 时整行纯展示。
 */
@Composable
fun ArtistAlbumText(
    song: Song,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    linkColor: Color = MaterialTheme.colorScheme.primary,
    onOpenArtist: ((Song) -> Unit)? = null,
    onOpenAlbum: ((Song) -> Unit)? = null,
) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        val artistClickable = onOpenArtist != null &&
            (!song.artistId.isNullOrBlank() || song.artist.isNotBlank())
        Text(
            text = song.artist.ifBlank { "未知歌手" },
            style = style,
            color = if (artistClickable) linkColor else color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (artistClickable) {
                Modifier
                    .clickable { onOpenArtist?.invoke(song) }
                    .padding(vertical = 6.dp, horizontal = 2.dp)
            } else {
                Modifier
            },
        )
        if (!song.album.isNullOrBlank()) {
            Text(text = " · ", style = style, color = color)
            val albumClickable = onOpenAlbum != null
            Text(
                text = song.album.orEmpty(),
                style = style,
                color = if (albumClickable) linkColor else color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (albumClickable) {
                    Modifier
                        .clickable { onOpenAlbum?.invoke(song) }
                        .padding(vertical = 6.dp, horizontal = 2.dp)
                } else {
                    Modifier
                },
            )
        }
    }
}
