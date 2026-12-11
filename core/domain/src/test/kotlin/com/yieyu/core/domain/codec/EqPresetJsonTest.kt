package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.EqCurves
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EqPresetJsonTest {

    private fun curve(name: String, gain: Float) =
        EqCurve(name = name, gainsDb = List(EqCurves.BANDS) { gain })

    @Test
    fun exportImportRoundTrip() {
        val curves = listOf(curve("人声", 1.5f), curve("低音 \"轰\"", -3f))
        val text = EqPresetJson.export(curves)
        val result = EqPresetJson.import(text)
        val success = result as EqPresetJson.ImportResult.Success
        assertEquals(EqCurves.normalizeAll(curves), success.curves)
        assertTrue(success.skipped.isEmpty())
        assertEquals(0, success.clampedCount)
    }

    @Test
    fun importSingleObjectAndBareArray() {
        val gains = List(EqCurves.BANDS) { 0 }.joinToString(",")
        val single = EqPresetJson.import("""{"name":"平坦","gainsDb":[$gains]}""")
        assertEquals(
            1,
            (single as EqPresetJson.ImportResult.Success).curves.size,
        )
        val array = EqPresetJson.import(
            """[{"name":"平坦","gainsDb":[$gains]}]""",
        )
        assertEquals(
            1,
            (array as EqPresetJson.ImportResult.Success).curves.size,
        )
    }

    @Test
    fun badEntriesSkippedWithReasons_goodOnesKept() {
        val gains = List(EqCurves.BANDS) { 0 }.joinToString(",")
        val text = """
            {"format":"yieyu-eq-presets","version":1,"bands":31,"presets":[
              {"name":"好的","gainsDb":[$gains]},
              {"name":"段数不对","gainsDb":[1,2,3]},
              {"gainsDb":[$gains]},
              {"name":"有字符串","gainsDb":[${List(EqCurves.BANDS) { "\"x\"" }
                .joinToString(",")}]}
            ]}
        """.trimIndent()
        val success = EqPresetJson.import(text)
            as EqPresetJson.ImportResult.Success
        assertEquals(listOf("好的"), success.curves.map { it.name })
        assertEquals(3, success.skipped.size)
    }

    @Test
    fun outOfRangeGainsClampedAndCounted() {
        val gains = List(EqCurves.BANDS) { EqCurves.RANGE_DB + 8f }
            .joinToString(",")
        val success = EqPresetJson.import(
            """{"name":"过载","gainsDb":[$gains]}""",
        ) as EqPresetJson.ImportResult.Success
        assertEquals(1, success.clampedCount)
        assertTrue(
            success.curves.single().gainsDb.all { it == EqCurves.RANGE_DB },
        )
    }

    @Test
    fun wrongFormatBandsAndBrokenJsonFailHonestly() {
        val wrongFormat = EqPresetJson.import(
            """{"format":"other-app","presets":[]}""",
        )
        assertTrue(wrongFormat is EqPresetJson.ImportResult.Failure)

        val wrongBands = EqPresetJson.import(
            """{"format":"yieyu-eq-presets","version":1,"bands":10,"presets":[]}""",
        )
        val bandsFailure = wrongBands as EqPresetJson.ImportResult.Failure
        assertTrue(bandsFailure.reason.contains("10"))

        assertTrue(
            EqPresetJson.import("{not json")
                is EqPresetJson.ImportResult.Failure,
        )
        assertTrue(
            EqPresetJson.import("") is EqPresetJson.ImportResult.Failure,
        )
        assertTrue(
            EqPresetJson.import("""{"format":"yieyu-eq-presets","presets":[]}""")
                is EqPresetJson.ImportResult.Failure,
        )
    }

    @Test
    fun duplicateNamesLastWins() {
        val text = EqPresetJson.export(
            listOf(curve("同名", 1f), curve("同名", 2f)),
        )
        val success = EqPresetJson.import(text)
            as EqPresetJson.ImportResult.Success
        assertEquals(1, success.curves.size)
        assertEquals(2f, success.curves.single().gainsDb.first(), 0.001f)
    }
}
