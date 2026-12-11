package com.yieyu.core.domain

import com.yieyu.core.domain.util.PinyinAnnotator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PinyinAnnotatorTest {

    @Test
    fun commonChars_havePinyinWithTone() {
        assertEquals("ài", PinyinAnnotator.pinyinOf('爱'))
        assertEquals("yīn", PinyinAnnotator.pinyinOf('音'))
        assertEquals("de", PinyinAnnotator.pinyinOf('的'))
    }

    @Test
    fun nonHan_returnsNull() {
        assertNull(PinyinAnnotator.pinyinOf('a'))
        assertNull(PinyinAnnotator.pinyinOf('あ'))
        assertNull(PinyinAnnotator.pinyinOf('1'))
    }

    @Test
    fun annotateLine_spacesSyllablesAndKeepsPunctuation() {
        assertEquals("wǒ ài yīn", PinyinAnnotator.annotateLine("我爱音"))
        val mixed = PinyinAnnotator.annotateLine("爱，love")
        assertTrue(mixed!!.startsWith("ài"))
        assertTrue(mixed.contains("，"))
    }

    @Test
    fun annotateLine_noHanReturnsNull() {
        assertNull(PinyinAnnotator.annotateLine("hello world"))
        assertNull(PinyinAnnotator.annotateLine(""))
    }

    @Test
    fun coverage_commonLyricIsFull() {
        assertEquals(1f, PinyinAnnotator.coverage("我爱你中国"), 0.001f)
        assertEquals(1f, PinyinAnnotator.coverage("no han here"), 0.001f)
        assertTrue(PinyinAnnotator.TABLE_SIZE > 4000)
    }
}
