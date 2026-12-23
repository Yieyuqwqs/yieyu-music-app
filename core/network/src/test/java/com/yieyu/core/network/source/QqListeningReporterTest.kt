package com.yieyu.core.network.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** QQ 听歌状态上报形态：param 只带数字 songId，回码判定对齐匿名探活实证
 * （404 param error / 1000 no login 都不算成功）。 */
class QqListeningReporterTest {

    @Test
    fun bodyCarriesNumericSongId() {
        val body = qqListeningBody(
            songId = 12345L, uin = "10001", musickey = "key", guid = "guid",
        )
        assertTrue(body.contains("\"songId\":12345"))
        assertTrue(body.contains("\"uin\":\"10001\""))
    }

    @Test
    fun resultCodeJudgement() {
        fun ok(json: String): Boolean =
            parseQqListeningOk(Json.parseToJsonElement(json).jsonObject)
        assertTrue(ok("""{"req_0":{"code":0,"data":{"code":0}}}"""))
        // 匿名探活实证的两种失败回码
        assertFalse(
            ok("""{"req_0":{"code":0,"data":{"code":404,"errmsg":"param error"}}}"""),
        )
        assertFalse(
            ok("""{"req_0":{"code":0,"data":{"code":1000,"errmsg":"no login"}}}"""),
        )
        assertFalse(ok("""{"code":0}"""))
    }
}
