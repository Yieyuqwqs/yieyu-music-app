package com.yieyu.core.domain.util

import com.yieyu.core.domain.util.RangeResponseValidator.Anomaly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeResponseValidatorTest {

    private data class Case(
        val name: String,
        val status: Int?,
        val position: Long,
        val requestedLength: Long? = null,
        val expectedTotal: Long? = null,
        val headers: Map<String, List<String>> = emptyMap(),
        val expected: Set<Anomaly>,
    )

    @Test
    fun inspect_tableDriven() {
        val cases = listOf(
            Case("200 full from zero", 200, 0, headers = mapOf("Content-Length" to listOf("1000")), expected = emptySet()),
            Case("200 ignores range", 200, 400, headers = mapOf("Content-Length" to listOf("1000")), expected = setOf(Anomaly.RANGE_IGNORED)),
            Case("206 exact", 206, 400, expectedTotal = 1000, headers = mapOf("Content-Range" to listOf("bytes 400-999/1000"), "Content-Length" to listOf("600")), expected = emptySet()),
            Case("206 unknown total", 206, 400, headers = mapOf("Content-Range" to listOf("bytes 400-999/*")), expected = emptySet()),
            Case("206 start mismatch", 206, 400, headers = mapOf("Content-Range" to listOf("bytes 0-999/1000")), expected = setOf(Anomaly.CONTENT_RANGE_START_MISMATCH)),
            Case("206 missing range", 206, 400, expected = setOf(Anomaly.CONTENT_RANGE_MISSING)),
            Case("206 malformed range", 206, 400, headers = mapOf("Content-Range" to listOf("bytes soon-later/1000")), expected = setOf(Anomaly.CONTENT_RANGE_MALFORMED)),
            Case("206 total not after end", 206, 400, headers = mapOf("Content-Range" to listOf("bytes 400-999/900")), expected = setOf(Anomaly.CONTENT_RANGE_TOTAL_MISMATCH)),
            Case("206 total changed", 206, 400, expectedTotal = 1200, headers = mapOf("Content-Range" to listOf("bytes 400-999/1000")), expected = setOf(Anomaly.CONTENT_RANGE_TOTAL_MISMATCH)),
            Case("206 content length mismatch", 206, 400, headers = mapOf("Content-Range" to listOf("bytes 400-999/1000"), "Content-Length" to listOf("599")), expected = setOf(Anomaly.CONTENT_LENGTH_MISMATCH)),
            Case("range gzip", 206, 400, headers = mapOf("Content-Range" to listOf("bytes 400-999/1000"), "Content-Encoding" to listOf("gzip")), expected = setOf(Anomaly.RANGE_GZIP)),
            Case("bounded gzip from zero", 206, 0, requestedLength = 100, headers = mapOf("Content-Range" to listOf("bytes 0-99/1000"), "Content-Encoding" to listOf("deflate, gzip")), expected = setOf(Anomaly.RANGE_GZIP)),
            Case("plain gzip no range", 200, 0, headers = mapOf("Content-Encoding" to listOf("gzip")), expected = emptySet()),
            Case("416 already complete", 416, 1000, headers = mapOf("Content-Range" to listOf("bytes */1000")), expected = emptySet()),
            Case("416 position not total", 416, 400, headers = mapOf("Content-Range" to listOf("bytes */1000")), expected = setOf(Anomaly.CONTENT_RANGE_START_MISMATCH)),
            Case("unknown status seek no range header", null, 400, expected = setOf(Anomaly.RANGE_IGNORED)),
            Case("unknown status partial header ok", null, 400, headers = mapOf("content-range" to listOf("bytes 400-999/1000")), expected = emptySet()),
            Case("evil combo", 206, 400, expectedTotal = 1200, headers = mapOf("Content-Range" to listOf("bytes 0-999/1000"), "Content-Length" to listOf("12"), "Content-Encoding" to listOf("gzip")), expected = setOf(Anomaly.CONTENT_RANGE_START_MISMATCH, Anomaly.CONTENT_RANGE_TOTAL_MISMATCH, Anomaly.CONTENT_LENGTH_MISMATCH, Anomaly.RANGE_GZIP)),
        )
        for (case in cases) {
            val observed = RangeResponseValidator.inspect(
                statusCode = case.status,
                position = case.position,
                requestedLength = case.requestedLength,
                expectedTotal = case.expectedTotal,
                headers = case.headers,
            )
            assertEquals(case.name, case.expected, observed.anomalies)
        }
        assertTrue(cases.size >= 15)
    }

    @Test
    fun parseContentRange_shapes() {
        assertEquals(
            RangeResponseValidator.ParsedRange(400, 999, 1000),
            RangeResponseValidator.parseContentRange("bytes 400-999/1000"),
        )
        assertEquals(
            RangeResponseValidator.ParsedRange(400, 999, null),
            RangeResponseValidator.parseContentRange("bytes 400-999/*"),
        )
        assertEquals(
            RangeResponseValidator.ParsedRange(null, null, 1000),
            RangeResponseValidator.parseContentRange("bytes */1000"),
        )
        assertEquals(null, RangeResponseValidator.parseContentRange(null))
        assertEquals(null, RangeResponseValidator.parseContentRange("items 0-1/2"))
        assertEquals(null, RangeResponseValidator.parseContentRange("bytes 999-400/1000"))
    }
}
