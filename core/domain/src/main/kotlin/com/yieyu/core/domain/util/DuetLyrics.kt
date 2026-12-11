package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.LyricLine
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
* 合唱双色歌词的行归属判定。
*
* 判定依据分三档，UI 必须把依据如实告诉用户，不许把推测装成事实：
* 1. [Basis.EXPLICIT_MARKERS]：歌词文本自带演唱者标记
* （「男：」「女：」「合：」「[男]」「【女】」「A：」「B：」等），逐行按标记归属，
* 无标记的行归合唱。标记是歌词源给的事实，最可信。
* 2. [Basis.ARTIST_DUET_ALTERNATING]：无标记，但歌手栏明确是两个人
* （「A & B」「A、B」「A feat. B」等），按行交替推测——
* 这只是推测，副歌合唱段会判错，UI 文案要写明。
* 3. [Basis.NONE]：单人或看不出双人，不上色、不改对齐（宁缺毋滥，
* 单人歌被交替上色是最伤的误判）。
*/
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
private val MARKER = Regex(
"""^\s*(?:[\[【(（]\s*)?(男|女|合|齐|A|B|1|2)\s*(?:[\]】)）])?\s*[:：]\s*""",
)
private val BRACKET_MARKER = Regex(
"""^\s*[\[【(（]\s*(男|女|合|齐|A|B|1|2)\s*[\]】)）]\s*[:：]?\s*""",
)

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
val token = MARKER.find(text)?.groupValues?.get(1)
?: BRACKET_MARKER.find(text)?.groupValues?.get(1)
?: return null
return when (token) {
"男", "A", "1" -> DuetVoice.FIRST
"女", "B", "2" -> DuetVoice.SECOND
else -> DuetVoice.BOTH
}
}

/** 去掉行首演唱标记后的正文（双色显示时标记本身是噪音） */
fun stripMarker(text: String): String =
MARKER.replaceFirst(text, "").let { BRACKET_MARKER.replaceFirst(it, "")}
.ifBlank { text}

/**
* 歌手栏拆两个人：只认明确分隔符，两边都非空且不超长才算。
* 「五月天」「Beyond」这类组合名拆不出，如实返回 null/null。
*/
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

/**
* 第二声部颜色：由强调色色相旋转 150° 派生，保证与第一声部（强调色）
* 明显区分又同属一套配色；明度按文字深浅钳制保对比度。
* 纯 ARGB 运算，domain 可测，UI 层转 Compose Color。
*/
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
