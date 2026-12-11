package com.yieyu.core.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 从专辑封面提取主色（Material You 风格动态取色） */
@Composable
fun rememberCoverColor(url: String?, fallback: Color): State<Color> {
    val context = LocalContext.current.applicationContext
    // 状态只按 url 重置（切歌先回 fallback 再取色）；fallback/context 变化由 Effect 处理，
    // 不进 remember 键，否则主题色一变就闪回默认色
    val state = remember(url) { mutableStateOf(fallback) }

    LaunchedEffect(url, fallback, context) {
        if (url.isNullOrBlank()) {
            state.value = fallback
            return@LaunchedEffect
        }
        state.value = extractDominantColor(context, url) ?: fallback
    }
    return state
}

private suspend fun extractDominantColor(context: Context, url: String): Color? =
    withContext(Dispatchers.IO) {
        try {
            val request = ImageRequest.Builder(context).data(url).size(96).build()
            val result = context.imageLoader.execute(request)
            if (result !is SuccessResult) return@withContext null
            val bitmap = result.drawable.toBitmap()
            val palette = Palette.from(bitmap).clearFilters().generate()
            val swatch = palette.dominantSwatch
                ?: palette.vibrantSwatch
                ?: palette.mutedSwatch
                ?: return@withContext null
            Color(swatch.rgb)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

private fun android.graphics.drawable.Drawable.toBitmap(): android.graphics.Bitmap {
    if (this is android.graphics.drawable.BitmapDrawable) return bitmap
    val width = intrinsicWidth.coerceAtLeast(1)
    val height = intrinsicHeight.coerceAtLeast(1)
    val bitmap = android.graphics.Bitmap.createBitmap(
        width,
        height,
        android.graphics.Bitmap.Config.ARGB_8888,
    )
    val canvas = android.graphics.Canvas(bitmap)
    setBounds(0, 0, canvas.width, canvas.height)
    draw(canvas)
    return bitmap
}
