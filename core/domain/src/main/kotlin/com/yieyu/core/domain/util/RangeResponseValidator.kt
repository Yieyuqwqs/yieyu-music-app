package com.yieyu.core.domain.util

/** Range 响应校验器：播放拉流只观测计数不拦截，智能缓存续传作拼接闸门；
 * 同一套判定，拦不拦由调用方决定。 */
object RangeResponseValidator {

    enum class Anomaly {
        /** 请求了 Range（position>0）服务器却回整份 200 */
        RANGE_IGNORED,

        /** 206 却没有 Content-Range */
        CONTENT_RANGE_MISSING,

        /** Content-Range 形态解析不出 */
        CONTENT_RANGE_MALFORMED,

        /** Content-Range 起点不等于请求 position（416 时 position 不等于 total） */
        CONTENT_RANGE_START_MISMATCH,

        /** total 不大于 end，或与已知总长不一致（内容已换了一份） */
        CONTENT_RANGE_TOTAL_MISMATCH,

        /** Content-Length 与区间长度不一致 */
        CONTENT_LENGTH_MISMATCH,

        /** Range 请求回了 gzip：压缩字节的偏移对不上原始偏移 */
        RANGE_GZIP,
    }

    /** Content-Range 解析结果；416 的 `bytes 星号/total` 起止为 null */
    data class ParsedRange(val start: Long?, val end: Long?, val total: Long?)

    data class Observation(
        val anomalies: Set<Anomaly>,
        val range: ParsedRange?,
    ) {
        val clean: Boolean get() = anomalies.isEmpty()
    }

    /**
     * 解析 `bytes start-end/total`（total 可为 *；416 为 `bytes 星号/total`）。
     * 形态不对返回 null。手写拆分不用正则：字段就三个数。
     */
    fun parseContentRange(value: String?): ParsedRange? {
        val text = value?.trim().orEmpty()
        val body = text.takeIf { it.startsWith("bytes ", ignoreCase = true) }
            ?.substring(6)?.trim()
            ?: return null
        val span = body.substringBefore('/')
        val totalText = body.substringAfter('/', missingDelimiterValue = "")
        // 无 '-' 时 startText 即整段 span（416 的 "*"）：不能给 missingDelimiterValue，
        // 否则 "*" 被吞成空串、416 形态永远解析不出
        val startText = span.substringBefore('-')
        val endText = span.substringAfter('-', missingDelimiterValue = "")
        val start = startText.toLongOrNull()
        val end = endText.toLongOrNull()
        val total = totalText.toLongOrNull()
        val shapeOk = totalText.isNotEmpty() &&
            (totalText == "*" || total != null) &&
            when {
                startText == "*" -> endText.isEmpty() && total != null
                else -> start != null && end != null && end >= start && start >= 0
            }
        return ParsedRange(start, end, total).takeIf { shapeOk }
    }

    /** 校验一次 Range 响应。[position] 是请求的起始偏移，
     * [requestedLength] 非空表示有界 Range，[expectedTotal] 是续传时 .part 已知的总长（内容换了就对不上）。 */
    fun inspect(
        statusCode: Int?,
        position: Long,
        requestedLength: Long? = null,
        expectedTotal: Long? = null,
        headers: Map<String, List<String>>,
    ): Observation {
        val header = { name: String ->
            headers.entries
                .firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value?.firstOrNull()
        }
        val rawRange = header("Content-Range")
        val range = parseContentRange(rawRange)
        val rangeRequested = position > 0 || requestedLength != null
        val gzip = header("Content-Encoding")
            ?.split(',')
            ?.any { it.trim().lowercase() in GZIP_TOKENS }
            ?: false
        val contentLength = header("Content-Length")?.trim()?.toLongOrNull()
        // 检查表：条件 -> 异常，顺序即上报顺序；新增判定加一行，
        // 不堆 if。range 为 null 时区间类检查自然不成立。
        val checks = listOf(
            (statusCode == 206 && rawRange == null) to Anomaly.CONTENT_RANGE_MISSING,
            (rawRange != null && range == null && statusCode in PARTIAL_STATUSES) to
                Anomaly.CONTENT_RANGE_MALFORMED,
            ((statusCode == 200 || (statusCode == null && rawRange == null)) &&
                position > 0) to Anomaly.RANGE_IGNORED,
            (rangeRequested && gzip) to Anomaly.RANGE_GZIP,
            (range?.start != null && range.start != position) to
                Anomaly.CONTENT_RANGE_START_MISMATCH,
            (statusCode == 416 && range?.total != null && position != range.total) to
                Anomaly.CONTENT_RANGE_START_MISMATCH,
            (range?.total != null && range.end != null && range.total <= range.end) to
                Anomaly.CONTENT_RANGE_TOTAL_MISMATCH,
            (expectedTotal != null && range?.total != null &&
                range.total != expectedTotal) to Anomaly.CONTENT_RANGE_TOTAL_MISMATCH,
            (range?.start != null && range.end != null && contentLength != null &&
                contentLength != range.end - range.start + 1) to
                Anomaly.CONTENT_LENGTH_MISMATCH,
        )
        return Observation(
            anomalies = checks.filter { it.first }.map { it.second }.toSet(),
            range = range,
        )
    }

    private val PARTIAL_STATUSES = setOf(206, 416, null)
    private val GZIP_TOKENS = setOf("gzip", "x-gzip")
}
