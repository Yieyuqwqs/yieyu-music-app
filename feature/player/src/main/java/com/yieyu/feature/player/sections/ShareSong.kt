package com.yieyu.feature.player.sections

import android.content.Context
import android.content.Intent
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.yieyu.core.domain.model.Song
import kotlinx.coroutines.flow.collect

/** 分享：纯文本「歌名 - 歌手（平台）」走系统分享面板 */
internal fun shareSong(context: Context, song: Song) {
    val text = "${song.title} - ${song.artist}（${song.source.label}）"
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
        putExtra(Intent.EXTRA_SUBJECT, song.title)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, "分享歌曲"))
    }
}
