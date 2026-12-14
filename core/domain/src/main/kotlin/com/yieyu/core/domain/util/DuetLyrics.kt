package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.LyricLine
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** 合唱双色歌词的行归属判定。 */
enum class DuetVoice { FIRST, SECOND, BOTH}

enum class DuetBasis(val label: String) {
EXPLICIT_MARKERS("按歌词自带的男/女/合标记分行"),
ARTIST_DUET_ALTERNATING("歌手为双人，按行交替推测（合唱段可能不准）"),
NONE("未识别为双人对唱"),
}

data class DuetAssignment(
val basis: DuetBasis,
/** 与输入行一一对应的归属；basis=NONE 时全为 BOTH（即不上色） */
val voices: List<DuetVoice>,
/** 展示用演唱者名（能拆出两个名字时）；拆不出为 null，UI 用「声部一/二」 */
val firstName: String? = null,
val secondName: String? = null,
) {
val isDuet: Boolean get() = basis!= DuetBasis.NONE
}

object DuetLyrics {

// 行首标记：男/女/合/齐/对唱声部 A/B/1/2，可带括号或冒号。
// 只认行首，避免把歌词正文里的「男：」台词误判成标记。
// 两种形态手写扫描：冒号形态（括号可有可无、冒号必备）先试，
// 括号形态（括号必备、冒号可有可无）兜底，与原两条正则同序。
private class MarkerMatch(val token: Char, val length: Int)

private fun markerAt(text: String, bracketRequired: Boolean): MarkerMatch? {
val index = TextScan.skipSpaces(text, 0)
val hasOpen = index < text.length && text[index] in "[【(（"
// 冒号形态的开括号是可选组：带括号试不通时回退到不带括号再试
val starts = when {
bracketRequired && !hasOpen -> emptyList()
hasOpen && !bracketRequired ->
listOf(TextScan.skipSpaces(text, index + 1), index)
hasOpen -> listOf(TextScan.skipSpaces(text, index + 1))
else -> listOf(index)
}
return starts.firstNotNullOfOrNull { markerTail(text, it, bracketRequired) }
}

private fun markerTail(
text: String,
tokenStart: Int,
bracketRequired: Boolean,
): MarkerMatch? {
val index = TextScan.skipSpaces(text, tokenStart + 1)
val hasClose = index < text.length && text[index] in "]】)）"
val tokenOk = tokenStart < text.length && text[tokenStart] in "男女合齐AB12"
// 闭括号可选组同理回退：吃掉闭括号后冒号对不上时，退回不吃再试
val tails = when {
!tokenOk || (bracketRequired && !hasClose) -> emptyList()
hasClose && !bracketRequired ->
listOf(TextScan.skipSpaces(text, index + 1), index)
hasClose -> listOf(TextScan.skipSpaces(text, index + 1))
else -> listOf(index)
}
return tails.firstNotNullOfOrNull { tail ->
val colon = tail < text.length && text[tail] in ":："
when {
colon -> MarkerMatch(text[tokenStart], TextScan.skipSpaces(text, tail + 1))
bracketRequired -> MarkerMatch(text[tokenStart], tail)
else -> null
}
}
}

/** 歌手栏拆双人的分隔符；「和/与」太容易出现在组合名里，不用 */
private val ARTIST_SEPARATORS = listOf(
" & ", "&", "、", " feat. ", " feat ", " featuring ", " ft. ", " with ", " x ", " X ", "／", "/",
)

fun classify(lines: List<LyricLine>, artist: String): DuetAssignment {
if (lines.isEmpty()) return DuetAssignment(DuetBasis.NONE, emptyList())

val marked = lines.map { markerVoice(it.text)}
val markedCount = marked.count { it!= null}
val distinctVoices = marked.filterNotNull().toSet()
// 至少两行带标记且出现两种声部才算显式对唱：
// 只有「合：」一种标记说明不了谁唱哪行
if (markedCount >= 2 && distinctVoices.size >= 2) {
val (first, second) = splitArtistNames(artist)
return DuetAssignment(
basis = DuetBasis.EXPLICIT_MARKERS,
voices = marked.map { it?: DuetVoice.BOTH},
firstName = first,
secondName = second,
)
}

val (first, second) = splitArtistNames(artist)
if (first!= null && second!= null && lines.size >= 4) {
return DuetAssignment(
basis = DuetBasis.ARTIST_DUET_ALTERNATING,
voices = lines.indices.map {
if (it % 2 == 0) DuetVoice.FIRST else DuetVoice.SECOND
},
firstName = first,
secondName = second,
)
}

return DuetAssignment(
basis = DuetBasis.NONE,
voices = List(lines.size) { DuetVoice.BOTH},
)
}

/** 行首标记对应的声部；无标记为 null。男/A/1 = 第一声部，女/B/2 = 第二声部 */
fun markerVoice(text: String): DuetVoice? {
val token = (markerAt(text, bracketRequired = false)
?: markerAt(text, bracketRequired = true))?.token ?: return null
return when (token) {
'男', 'A', '1' -> DuetVoice.FIRST
'女', 'B', '2' -> DuetVoice.SECOND
else -> DuetVoice.BOTH
}
}

/** 去掉行首演唱标记后的正文（双色显示时标记本身是噪音） */
fun stripMarker(text: String): String {
val afterColon = markerAt(text, bracketRequired = false)
?.let { text.substring(it.length) } ?: text
val stripped = markerAt(afterColon, bracketRequired = true)
?.let { afterColon.substring(it.length) } ?: afterColon
return stripped.ifBlank { text }
}

/** 歌手栏拆两个人：只认明确分隔符，两边都非空且不超长才算。「五月天」「Beyond」这类组合名拆不出，
 * 如实返回 null/null。 */
fun splitArtistNames(artist: String): Pair<String?, String?> {
val clean = artist.trim()
if (clean.isEmpty()) return null to null
for (separator in ARTIST_SEPARATORS) {
val index = clean.indexOf(separator, ignoreCase = true)
if (index <= 0) continue
val first = clean.substring(0, index).trim()
val second = clean.substring(index + separator.length).trim()
.substringBefore("、").substringBefore(" & ").trim()
if (first.isNotEmpty() && second.isNotEmpty() &&
first.length <= 24 && second.length <= 24
) {
return first to second
}
}
return null to null
}

/** 第二声部颜色：由强调色色相旋转 150° 派生，保证与第一声部（强调色）明显区分又同属一套配色；
 * 明度按文字深浅钳制保对比度。纯 ARGB 运算，domain 可测，UI 层转 Compose Color。 */
fun secondVoiceArgb(accentArgb: Int, darkText: Boolean): Int {
val r = (accentArgb shr 16) and 0xFF
val g = (accentArgb shr 8) and 0xFF
val b = accentArgb and 0xFF
val (h, s, l) = rgbToHsl(r, g, b)
val rotated = (h + 150f) % 360f
// 强调色可能是灰（饱和度≈0），旋转后还是灰、和第一声部分不开：
// 给足饱和度下限，第二声部必须一眼能分
val saturation = max(s, 0.55f)
val lightness = if (darkText) min(l, 0.38f) else max(l, 0.68f)
val (or, og, ob) = hslToRgb(rotated, saturation, lightness)
return (0xFF shl 24) or (or shl 16) or (og shl 8) or ob
}

private fun rgbToHsl(r: Int, g: Int, b: Int): Triple<Float, Float, Float> {
val rf = r / 255f
val gf = g / 255f
val bf = b / 255f
val maxC = max(rf, max(gf, bf))
val minC = min(rf, min(gf, bf))
val lightness = (maxC + minC) / 2f
if (maxC == minC) return Triple(0f, 0f, lightness)
val delta = maxC - minC
val saturation = if (lightness > 0.5f) {
delta / (2f - maxC - minC)
} else {
delta / (maxC + minC)
}
val hue = when (maxC) {
rf -> 60f * (((gf - bf) / delta) % 6f)
gf -> 60f * ((bf - rf) / delta + 2f)
else -> 60f * ((rf - gf) / delta + 4f)
}
return Triple((hue + 360f) % 360f, saturation, lightness)
}

private fun hslToRgb(h: Float, s: Float, l: Float): Triple<Int, Int, Int> {
val c = (1f - abs(2f * l - 1f)) * s
val x = c * (1f - abs((h / 60f) % 2f - 1f))
val m = l - c / 2f
val (rf, gf, bf) = when {
h < 60f -> Triple(c, x, 0f)
h < 120f -> Triple(x, c, 0f)
h < 180f -> Triple(0f, c, x)
h < 240f -> Triple(0f, x, c)
h < 300f -> Triple(x, 0f, c)
else -> Triple(c, 0f, x)
}
return Triple(
((rf + m) * 255f).toInt().coerceIn(0, 255),
((gf + m) * 255f).toInt().coerceIn(0, 255),
((bf + m) * 255f).toInt().coerceIn(0, 255),
)
}
}
