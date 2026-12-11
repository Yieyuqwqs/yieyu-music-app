package com.yieyu.music

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.util.PlaylistShareCodec

/**
 * 歌单分享码弹窗：二维码图（本地 ZXing 生成）+ 文本码（可复制/系统分享）。
 *
 * 歌曲太多二维码装不下时只给文本码并明说，不生成扫不出的二维码；
 * 本地文件歌曲不进码，跳过几首如实标注（见 PlaylistShareCodec）。
 */
@Composable
internal fun PlaylistShareDialog(
    playlist: UserPlaylist,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val encoded = remember(playlist.id, playlist.songs) {
        PlaylistShareCodec.encode(playlist)
    }
    val qrBitmap = remember(encoded.code) {
        if (encoded.fitsQr) encodeQrBitmap(encoded.code) else null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("分享歌单「${playlist.name}」") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "共 ${encoded.songCount} 首进分享码" +
                        if (encoded.skippedLocalCount > 0) {
                            "（${encoded.skippedLocalCount} 首本地文件不在码里，别人播不了）"
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                if (qrBitmap != null) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = "歌单分享二维码",
                        modifier = Modifier.size(220.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "对方在「歌单 → 导入歌单」选这张二维码图片，或粘贴下方分享码即可导入",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = "歌单歌曲较多，二维码装不下，请复制下方文本分享码发送",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(12.dp))
                SelectionContainer {
                    Text(
                        text = encoded.code,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(encoded.code))
                    onMessage("分享码已复制")
                }) { Text("复制分享码") }
                TextButton(onClick = {
                    val shareText = "我分享了一个歌单「${playlist.name}」" +
                        "（${encoded.songCount} 首），复制这段打开夜雨音乐，" +
                        "在「歌单 → 导入歌单」粘贴导入：\n${encoded.code}"
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, shareText)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(intent, "分享歌单"))
                    }.onFailure { onMessage("没有可用的分享应用") }
                }) { Text("分享") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

/** 分享码 → 二维码位图（本地生成，与扫码登录同一套 ZXing 用法） */
internal fun encodeQrBitmap(content: String, size: Int = 640): Bitmap? = runCatching {
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
    Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565).apply {
        for (x in 0 until size) {
            for (y in 0 until size) {
                setPixel(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            }
        }
    }
}.getOrNull()

/**
 * 从图片 Uri 解码二维码文本（导入页「选二维码图片」用）。
 * 大图先降采样再解（内存小、解码快）；解不出返回 null。
 * 同步 IO，调用方放 IO 线程。
 */
internal fun decodeQrImage(context: Context, uri: Uri): String? {
    val bitmap = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val bytes = input.readBytes()
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) {
                sample *= 2
            }
            BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )
        }
    }.getOrNull() ?: return null
    return try {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val source = RGBLuminanceSource(width, height, pixels)
        val binary = BinaryBitmap(HybridBinarizer(source))
        runCatching { MultiFormatReader().decode(binary).text }.getOrNull()
            ?: runCatching {
                // 反色图（深色底二维码）再试一次
                val inverted = BinaryBitmap(HybridBinarizer(source.invert()))
                MultiFormatReader().decode(inverted).text
            }.getOrNull()
    } finally {
        bitmap.recycle()
    }
}
