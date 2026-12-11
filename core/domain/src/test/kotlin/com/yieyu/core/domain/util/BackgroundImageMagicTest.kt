package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackgroundImageMagicTest {

    @Test
    fun `detects ordinary formats`() {
        assertEquals(
            BackgroundImageMagic.Format.JPEG,
            BackgroundImageMagic.detect(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()),
            ),
        )
        assertEquals(
            BackgroundImageMagic.Format.PNG,
            BackgroundImageMagic.detect(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            ),
        )
        assertEquals(
            BackgroundImageMagic.Format.WEBP,
            BackgroundImageMagic.detect("RIFFxxxxWEBP".toByteArray()),
        )
        assertEquals(
            BackgroundImageMagic.Format.HEIF,
            BackgroundImageMagic.detect("xxxxftypheic".toByteArray()),
        )
        assertNull(BackgroundImageMagic.detect("not an image".toByteArray()))
        assertNull(BackgroundImageMagic.detect(byteArrayOf(1, 2)))
    }
}
