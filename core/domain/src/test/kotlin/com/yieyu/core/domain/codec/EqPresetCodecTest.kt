package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.EqCurves
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户均衡曲线的校验与存档编解码（纯 JVM，不用起模拟器）。
 *
 * 这里测的都是"错了不报错、只是声音怪"的地方：
 * 段数少一个会整段错位、存档里一条坏记录不该带走全部曲线、
 * 同名保存要后者覆盖前者、名字为空/超长得被拦下来。
 */
class EqPresetCodecTest {

    private fun gains(value: Float = 0f): List<Float> = List(EqCurves.BANDS) { value }

    private fun curve(name: String, value: Float = 0f) = EqCurve(name, gains(value))

    // ---------- 校验 ----------

    @Test
    fun normalize_rejectsWrongBandCount() {
        assertNull("30 段必须拒绝（不能猜该补哪一段）", EqCurves.normalize(EqCurve("x", List(30) { 0f })))
        assertNull("32 段同样拒绝", EqCurves.normalize(EqCurve("x", List(32) { 0f })))
        assertNotNull(EqCurves.normalize(curve("ok")))
    }

    @Test
    fun normalize_clampsOutOfRange() {
        val hot = List(EqCurves.BANDS) { 40f }
        val cold = List(EqCurves.BANDS) { -40f }
        assertEquals(EqCurves.RANGE_DB, EqCurves.normalize(EqCurve("hot", hot))!!.gainsDb.first())
        assertEquals(-EqCurves.RANGE_DB, EqCurves.normalize(EqCurve("cold", cold))!!.gainsDb.first())
    }

    @Test
    fun normalize_rejectsNaN() {
        val broken = MutableList(EqCurves.BANDS) { 0f }.also { it[3] = Float.NaN }
        assertNull("NaN 进了滤波器就是爆音", EqCurves.normalize(EqCurve("nan", broken)))
    }

    @Test
    fun normalize_sanitizesName() {
        assertEquals("低音+3", EqCurves.sanitizeName("  低音+3  "))
        assertEquals("a b c", EqCurves.sanitizeName("a   b\tc"))
        assertEquals(EqCurves.NAME_MAX, EqCurves.sanitizeName("长".repeat(40)).length)
        assertNull("空白名字必须拒绝", EqCurves.normalize(EqCurve("   ", gains())))
    }

    @Test
    fun normalizeAll_keepsLastOfSameName() {
        val merged = EqCurves.normalizeAll(listOf(curve("睡前", 1f), curve("通勤", 2f), curve("睡前", 3f)))
        assertEquals(listOf("通勤", "睡前"), merged.map { it.name })
        assertEquals(3f, merged.last().gainsDb.first())
    }

    // ---------- 编解码 ----------

    @Test
    fun encodeDecode_roundTrips() {
        val curves = listOf(curve("睡前", 3.5f), curve("通勤", -2f))
        assertEquals(curves, EqPresetCodec.decode(EqPresetCodec.encode(curves)))
    }

    @Test
    fun decode_emptyInputReturnsEmptyList() {
        assertTrue(EqPresetCodec.decode(null).isEmpty())
        assertTrue(EqPresetCodec.decode("").isEmpty())
        assertTrue(EqPresetCodec.decode("   ").isEmpty())
    }

    @Test
    fun decode_skipsBrokenRecordButKeepsGoodOnes() {
        val good = EqPresetCodec.encode(listOf(curve("好的", 1f)))
        val brokenRecord = listOf(EqPresetCodec.VERSION, "坏的", "1", "2").joinToString("\u001F")
        val text = listOf(good, brokenRecord).joinToString("\u001E")
        assertEquals(listOf("好的"), EqPresetCodec.decode(text).map { it.name })
    }

    @Test
    fun decode_dropsUnknownVersion() {
        val text = listOf("99", "旧版", *Array(EqCurves.BANDS) { "0" }).joinToString("\u001F")
        assertTrue("版本不认识就整条丢，不猜格式", EqPresetCodec.decode(text).isEmpty())
    }

    @Test
    fun decode_survivesGarbage() {
        assertTrue(EqPresetCodec.decode("\u001E\u001E\u0000乱码\u001E").isEmpty())
    }

    @Test
    fun encode_normalizesBeforeWriting() {
        // 越界值在落盘前就被夹住：读回来必须是 ±12 以内
        val text = EqPresetCodec.encode(listOf(EqCurve("猛", List(EqCurves.BANDS) { 99f })))
        val decoded = EqPresetCodec.decode(text)
        assertEquals(1, decoded.size)
        assertTrue(decoded.first().gainsDb.all { it == EqCurves.RANGE_DB })
    }
}
