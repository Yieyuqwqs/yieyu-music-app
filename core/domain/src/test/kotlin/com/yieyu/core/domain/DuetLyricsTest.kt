package com.yieyu.core.domain

import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.util.DuetBasis
import com.yieyu.core.domain.util.DuetLyrics
import com.yieyu.core.domain.util.DuetVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuetLyricsTest {

private fun lines(vararg texts: String) =
texts.mapIndexed { index, text -> LyricLine(index * 3000L, text)}

@Test
fun explicitMarkers_classifyByMarker() {
val result = DuetLyrics.classify(
lines("男：我先唱", "女：我接上", "合：一起唱", "没有标记的一行"),
artist = "甲 & 乙",
)
assertEquals(DuetBasis.EXPLICIT_MARKERS, result.basis)
assertEquals(
listOf(DuetVoice.FIRST, DuetVoice.SECOND, DuetVoice.BOTH, DuetVoice.BOTH),
result.voices,
)
assertEquals("甲", result.firstName)
assertEquals("乙", result.secondName)
}

@Test
fun bracketMarkers_andAbMarkers() {
val result = DuetLyrics.classify(
lines("[男]第一句", "【女】第二句"),
artist = "某组合",
)
assertEquals(DuetBasis.EXPLICIT_MARKERS, result.basis)
assertEquals(DuetVoice.FIRST, DuetLyrics.markerVoice("A：hello"))
assertEquals(DuetVoice.SECOND, DuetLyrics.markerVoice("B: hello"))
assertNull(DuetLyrics.markerVoice("他说男：你好"))
}

@Test
fun onlyChorusMarkers_notDuet() {
val result = DuetLyrics.classify(
lines("合：一起", "合：再一起", "普通行", "又一行"),
artist = "单人歌手",
)
assertEquals(DuetBasis.NONE, result.basis)
assertFalse(result.isDuet)
}

@Test
fun twoArtists_alternatingGuess() {
val result = DuetLyrics.classify(
lines("一", "二", "三", "四"),
artist = "周杰伦 & 蔡依林",
)
assertEquals(DuetBasis.ARTIST_DUET_ALTERNATING, result.basis)
assertEquals(
listOf(DuetVoice.FIRST, DuetVoice.SECOND, DuetVoice.FIRST, DuetVoice.SECOND),
result.voices,
)
}

@Test
fun soloArtist_neverAlternating() {
val result = DuetLyrics.classify(
lines("一", "二", "三", "四", "五"),
artist = "五月天",
)
assertEquals(DuetBasis.NONE, result.basis)
assertTrue(result.voices.all { it == DuetVoice.BOTH})
}

@Test
fun splitArtistNames_separators() {
assertEquals("甲" to "乙", DuetLyrics.splitArtistNames("甲、乙"))
assertEquals("甲" to "乙", DuetLyrics.splitArtistNames("甲 feat. 乙"))
assertEquals(null to null, DuetLyrics.splitArtistNames("Beyond"))
assertEquals(null to null, DuetLyrics.splitArtistNames(""))
}

@Test
fun stripMarker_removesPrefixOnly() {
assertEquals("我先唱", DuetLyrics.stripMarker("男：我先唱"))
assertEquals("第一句", DuetLyrics.stripMarker("[男]第一句"))
assertEquals("普通歌词", DuetLyrics.stripMarker("普通歌词"))
}

@Test
fun secondVoice_differsFromAccentAndStaysOpaque() {
val accent = 0xFF3D5A80.toInt()
val second = DuetLyrics.secondVoiceArgb(accent, darkText = false)
assertNotEquals(accent, second)
assertEquals(0xFF, (second ushr 24) and 0xFF)
// 灰色强调色也要分得出第二声部（饱和度下限）
val graySecond = DuetLyrics.secondVoiceArgb(0xFF808080.toInt(), darkText = false)
val r = (graySecond shr 16) and 0xFF
val g = (graySecond shr 8) and 0xFF
val b = graySecond and 0xFF
assertTrue(maxOf(r, g, b) - minOf(r, g, b) > 40)
}
}
