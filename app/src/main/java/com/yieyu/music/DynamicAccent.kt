package com.yieyu.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 封面动态取色：每首歌的封面只提取一次，结果按封面地址哈希缓存进 app_prefs（上限 64 条，超出淘汰最旧），
 * 切回听过的歌零计算。提取在 IO 线程做 96px 缩略图的饱和度加权主色统计，不吃运行时帧预算。 */
object CoverAccentCache {

    private const val PREFS = "app_prefs"
    private const val KEY = "cover_accent_cache"
    private const val MAX_ENTRIES = 64

    suspend fun accentFor(context: Context, coverUrl: String): Int? {
        val appContext = context.applicationContext
        val cacheKey = coverUrl.hashCode().toString(16)
        readCache(appContext)[cacheKey]?.let { return it }
        val extracted = extract(appContext, coverUrl) ?: return null
        writeCache(appContext, cacheKey, extracted)
        return extracted
    }

    private fun readCache(context: Context): LinkedHashMap<String, Int> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null).orEmpty()
        val map = LinkedHashMap<String, Int>()
        raw.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            (eq <= 0).takeIf { it }?.let { _ -> return@forEach }
            line.substring(eq + 1).toIntOrNull()?.let {
                map[line.substring(0, eq)] = it
            }
        }
        return map
    }

    private fun writeCache(context: Context, key: String, argb: Int) {
        val map = readCache(context)
        map.remove(key)
        map[key] = argb
        while (map.size > MAX_ENTRIES) {
            map.remove(map.keys.first())
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, map.entries.joinToString("\n") { "${it.key}=${it.value}" })
            .apply()
    }

    private suspend fun extract(context: Context, coverUrl: String): Int? =
        withContext(Dispatchers.IO) {
            try {
                val request = ImageRequest.Builder(context)
                    .data(coverUrl)
                    .size(96)
                    .allowHardware(false)
                    .build()
                val result = context.imageLoader.execute(request)
                val success = result as? SuccessResult
                    ?: return@withContext null
                val drawable = success.drawable
                val bitmap = (drawable as?
                    android.graphics.drawable.BitmapDrawable)?.bitmap
                    ?: run {
                    val w = drawable.intrinsicWidth.coerceIn(1, 96)
                    val h = drawable.intrinsicHeight.coerceIn(1, 96)
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                        val canvas = android.graphics.Canvas(bmp)
                        drawable.setBounds(0, 0, w, h)
                        drawable.draw(canvas)
                    }
                }
                dominantAccent(bitmap)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    /** 饱和度加权主色：按 4bit/通道分桶，权重 = 像素数 × (0.25 + 饱和度)，灰白黑不抢戏；胜出桶取平均色，
     * 再把明度钳进适合做强调色的区间。 */
    internal fun dominantAccent(bitmap: Bitmap): Int? {
        val buckets = HashMap<Int, LongArray>() // key -> [权重*1000, r和, g和, b和, 数]
        val step = maxOf(1, minOf(bitmap.width, bitmap.height) / 48)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                (AndroidColor.alpha(pixel) >= 128).takeIf { it }?.let { _ ->
                    val r = AndroidColor.red(pixel)
                    val g = AndroidColor.green(pixel)
                    val b = AndroidColor.blue(pixel)
                    val max = maxOf(r, g, b)
                    val min = minOf(r, g, b)
                    // max=0 时 min 亦为 0，分子为 0，分母钳到 1 即得饱和度 0
                    val saturation = (max - min).toFloat() / max.coerceAtLeast(1)
                    val weight = ((0.25f + saturation) * 1000).toLong()
                    val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
                    val bucket = buckets.getOrPut(key) { LongArray(5) }
                    bucket[0] += weight
                    bucket[1] += r.toLong() * weight
                    bucket[2] += g.toLong() * weight
                    bucket[3] += b.toLong() * weight
                    bucket[4] += 1
                }
                x += step
            }
            y += step
        }
        val best = buckets.values.maxByOrNull { it[0] } ?: return null
        (best[0] <= 0L).takeIf { it }?.let { _ -> return null }
        val r = (best[1] / best[0]).toInt().coerceIn(0, 255)
        val g = (best[2] / best[0]).toInt().coerceIn(0, 255)
        val b = (best[3] / best[0]).toInt().coerceIn(0, 255)
        val hsv = FloatArray(3)
        AndroidColor.RGBToHSV(r, g, b, hsv)
        // 强调色要能在玻璃面上看清：饱和度不足补一点，明度钳在中段
        hsv[1] = hsv[1].coerceIn(0.35f, 0.85f)
        hsv[2] = hsv[2].coerceIn(0.45f, 0.85f)
        return AndroidColor.HSVToColor(hsv) or 0xFF000000.toInt()
    }
}
