package com.yieyu.core.domain.util

/** 日志脱敏：崩溃堆栈/诊断文本落盘与分享前统一过一遍。堆栈里本不该有凭据，但异常 message 经常把请求头、直链 URL、
 * 平台 cookie 串原样带出来（OkHttp/解析层报错尤其如此）。
 *
 * 手写七遍扫描（不用正则），遍序与每遍的匹配口径与原正则逐遍等价：
 * Cookie 整行 → 键值对 → Bearer → URL 参数 → URL userinfo → 邮箱 → 手机号。
 * 字符类（空白/数字/词字符/大小写折叠）走 [TextScan] 的 ASCII 口径。 */
object LogRedactor {

    const val MASK = "[已脱敏]"

    /** 播放链路防御日志统一 tag（解析/播放器共用，logcat 按此过滤） */
    const val PLAYBACK_LOG_TAG = "yieyu-playback"

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = maskCookieLines(text)
        out = maskKeyValues(out)
        out = maskBearer(out)
        out = maskUrlParams(out)
        out = maskUrlUserinfo(out)
        out = maskEmails(out)
        out = maskPhones(out)
        return out
    }

    // 第一遍：Cookie 头整行。值里有分号分隔的多段，键值遍只抹第一段，这里整行抹掉。
    // 行首可有空格/制表，(set-)?cookie 后空格/制表、:=、空格/制表，行内余下至少一字才算命中
    // （余下全是空格时原正则回退一格空格给 .+，组1 因此少吃一个空格，这里同口径）。
    private fun maskCookieLines(text: String): String {
        val out = StringBuilder(text.length)
        var lineStart = 0
        while (lineStart <= text.length) {
            val lineEnd = TextScan.runEnd(text, lineStart) { !TextScan.isLineTerminator(it) }
            val terminatorEnd = when {
                lineEnd >= text.length -> lineEnd
                text[lineEnd] == '\r' && lineEnd + 1 < text.length &&
                    text[lineEnd + 1] == '\n' -> lineEnd + 2
                else -> lineEnd + 1
            }
            val groupEnd = cookieLineGroupEnd(text, lineStart, lineEnd)
            out.append(text, lineStart, groupEnd.takeIf { it >= 0 } ?: lineEnd)
            groupEnd.takeIf { it >= 0 }?.let { out.append(MASK) }
            out.append(text, lineEnd, terminatorEnd)
            if (terminatorEnd >= text.length) break
            lineStart = terminatorEnd
        }
        return out.toString()
    }

    /** Cookie 行组1（行首到值前）的结束下标；不是 Cookie 行或值为空返回 -1 */
    private fun cookieLineGroupEnd(text: String, lineStart: Int, lineEnd: Int): Int {
        var index = TextScan.runEnd(text, lineStart) { it == ' ' || it == '\t' }
        index = when {
            TextScan.startsWithIgnoreCase(text, index, "set-cookie") -> index + 10
            TextScan.startsWithIgnoreCase(text, index, "cookie") -> index + 6
            else -> return -1
        }
        index = TextScan.runEnd(text, index) { it == ' ' || it == '\t' }
        if (index >= lineEnd || (text[index] != ':' && text[index] != '=')) return -1
        val afterSeparator = index + 1
        val valueStart = TextScan.runEnd(text, afterSeparator) { it == ' ' || it == '\t' }
        return when {
            valueStart < lineEnd -> valueStart
            afterSeparator < lineEnd -> lineEnd - 1
            else -> -1
        }
    }

    // 第二遍：键名即凭据的键值对。键名表顺序即原交替顺序（先命中者胜）；
    // 段间 [_-]? 表示可有可无的一个下划线/连字符（apiKey/api_key/api-key 同认）。
    private val KEY_PATTERNS: List<List<String>> = listOf(
        listOf("cookie"),
        listOf("set-cookie"),
        listOf("authorization"),
        listOf("x-request-key"),
        listOf("api", "key"),
        listOf(SensitiveStrings.authstField),
        // 网关卡密的各种键名：IKUN 请求体的 authst、设置项 gatewayCardKey/cardKey、中文「卡密」
        listOf("gateway", "card", "key"),
        listOf("card", "key"),
        listOf("卡密"),
        listOf("access", "token"),
        listOf("refresh", "token"),
        listOf("id", "token"),
        listOf("token"),
        listOf("password"),
        listOf("passwd"),
        listOf("secret"),
        listOf("session", "id"),
        listOf("music_u"),
        listOf(SensitiveStrings.qqQmKeystField),
        listOf("uin"),
        listOf("p_skey"),
        listOf("skey"),
        listOf("csrf", "token"),
        listOf(SensitiveStrings.qqQrsigField),
        listOf("dfid"),
    )

    /** 在 [start] 处试一个键名形态，命中返回键名结束下标，否则 -1 */
    private fun keyEndAt(text: String, start: Int, segments: List<String>): Int {
        var index = start
        for ((position, segment) in segments.withIndex()) {
            val separator = position > 0 && index < text.length &&
                text[index] in "_-"
            index += separator.asBit()
            index = when {
                TextScan.startsWithIgnoreCase(text, index, segment) ->
                    index + segment.length
                else -> return -1
            }
        }
        return index
    }

    private fun maskKeyValues(text: String): String =
        TextScan.splice(text) { index ->
            keyValueAt(text, index)?.let { match ->
                match.valueEnd to text.substring(index, match.valueStart) + MASK
            }
        }

    private class KeyValueMatch(val valueStart: Int, val valueEnd: Int)

    /**
     * 在 [start] 处试一对键值：键名 + 分隔（空白? 引号? 空白? [:=：] 空白? 引号?）
     * + 可选 Bearer 前缀 + 值。值可带 Bearer 前缀（Authorization: Bearer <jwt>）：
     * 必须连令牌一起抹，只抹掉 Bearer 一词会把令牌留在日志里；Bearer 后没值时
     * 回退成把 Bearer 本身当值抹（原正则的回退口径）。
     * 值止于空白/引号/逗号/分号/右括号，且不吃 &参数名= 形态的下一参数。
     * 返回的 valueStart 是分隔结束处（Bearer 之前），替换时键名与分隔原样保留。
     */
    private fun keyValueAt(text: String, start: Int): KeyValueMatch? =
        KEY_PATTERNS.firstNotNullOfOrNull { segments ->
            keyEndAt(text, start, segments).takeIf { it >= 0 }
                ?.let { keyValueTail(text, it) }
        }

    private fun keyValueTail(text: String, keyEnd: Int): KeyValueMatch? {
        val beforeQuote = TextScan.skipSpaces(text, keyEnd)
        return listOf(true, false).firstNotNullOfOrNull { quoteTaken ->
            val quoteOk = !quoteTaken || (beforeQuote < text.length &&
                text[beforeQuote] in "\"'")
            val afterQuote = beforeQuote + quoteTaken.asBit()
            val separatorAt = TextScan.skipSpaces(text, afterQuote)
            val separatorOk = quoteOk && separatorAt < text.length &&
                text[separatorAt] in ":=："
            val valueBase = TextScan.skipSpaces(text, separatorAt + 1)
            listOf(true, false).takeIf { separatorOk }
                ?.firstNotNullOfOrNull { valueQuoteTaken ->
                    keyValueFrom(text, valueBase, valueQuoteTaken)
                }
        }
    }

    private fun keyValueFrom(
        text: String,
        valueBase: Int,
        quoteTaken: Boolean,
    ): KeyValueMatch? {
        val quoteOk = !quoteTaken || (valueBase < text.length &&
            text[valueBase] in "\"'")
        val valueStart = valueBase + quoteTaken.asBit()
        val bearerEnd = bearerValueStart(text, valueStart)
            ?.let { afterBearer ->
                keyValueEnd(text, afterBearer).takeIf { it > afterBearer }
            }
        val plainEnd = keyValueEnd(text, valueStart).takeIf { it > valueStart }
        return (bearerEnd ?: plainEnd)
            ?.let { KeyValueMatch(valueStart, it) }
            .takeIf { quoteOk }
    }

    /** 值以 Bearer + 空白开头时返回令牌起始下标，否则 null */
    private fun bearerValueStart(text: String, valueStart: Int): Int? {
        val afterWord = valueStart + "bearer".length
        val afterSpaces = TextScan.skipSpaces(text, afterWord)
        return afterSpaces.takeIf {
            it > afterWord &&
                TextScan.startsWithIgnoreCase(text, valueStart, "bearer")
        }
    }

    /** 键值的值结束下标：止于空白/引号/逗号/分号/右括号，或 &参数名= 之前 */
    private fun keyValueEnd(text: String, valueStart: Int): Int {
        var index = valueStart
        while (index < text.length) {
            val char = text[index]
            if (TextScan.isSpace(char) || char in "\"',;}]") break
            if (char == '&' && isAmpParamAhead(text, index)) break
            index++
        }
        return index
    }

    /** [ampIndex] 处的 & 是否带出下一个参数（&参数名=），是则值在此之前收尾 */
    private fun isAmpParamAhead(text: String, ampIndex: Int): Boolean {
        val nameEnd = TextScan.runEnd(text, ampIndex + 1) {
            TextScan.isAlnum(it) || it == '-' || it == '_'
        }
        return nameEnd > ampIndex + 1 && nameEnd < text.length && text[nameEnd] == '='
    }

    // 第三遍：Bearer 令牌（Authorization 值被单独打印时）。词边界为 ASCII 口径。
    private fun maskBearer(text: String): String =
        TextScan.splice(text) { index ->
            bearerTokenEnd(text, index).takeIf { it >= 0 }
                ?.let { it to "Bearer $MASK" }
        }

    private fun bearerTokenEnd(text: String, start: Int): Int {
        val afterWord = start + "bearer".length
        val tokenStart = TextScan.skipSpaces(text, afterWord)
        val tokenEnd = TextScan.runEnd(text, tokenStart) {
            TextScan.isAlnum(it) || it in "._~+/=-"
        }
        val valid = TextScan.isBoundary(text, start) &&
            TextScan.startsWithIgnoreCase(text, start, "bearer") &&
            tokenStart > afterWord && tokenEnd > tokenStart
        return tokenEnd.takeIf { valid } ?: -1
    }

    // 第四遍：URL 查询串里的签名/令牌参数（音频直链的 sign/authkey 等）。
    // 参数名表顺序即原交替顺序（sign 先于 signature 试、失败再试长名，这里同序）。
    private val URL_PARAM_NAMES = listOf(
        "token", "access_token", "sign", "signature", "auth", "authkey", SensitiveStrings.authstField,
        "gateway_card_key", "card_key", "cardkey", "key", "api_key",
        "cookie", "session", "expires", "ossaccesskeyid", "x-amz-signature",
        "dfid", SensitiveStrings.qqQrsigField, "uin",
    )

    private fun maskUrlParams(text: String): String =
        TextScan.splice(text) { index ->
            urlParamAt(text, index)?.let { match ->
                match.valueEnd to text.substring(index, match.valueStart) + MASK
            }
        }

    private fun urlParamAt(text: String, start: Int): KeyValueMatch? =
        URL_PARAM_NAMES.takeIf { text[start] in "?&" }
            ?.firstNotNullOfOrNull { name ->
                val nameStart = start + 1
                val equals = nameStart + name.length
                val valueStart = equals + 1
                val valueEnd = TextScan.runEnd(text, valueStart) {
                    it != '&' && !TextScan.isSpace(it) && it !in "\"'"
                }
                val valid = TextScan.startsWithIgnoreCase(text, nameStart, name) &&
                    equals < text.length && text[equals] == '=' &&
                    valueEnd > valueStart
                KeyValueMatch(valueStart, valueEnd).takeIf { valid }
            }

    // 第五遍：URL 内嵌账号密码 https://user:pass@host，整段 userinfo 抹掉。
    private fun maskUrlUserinfo(text: String): String =
        TextScan.splice(text) { index ->
            val userinfoStart = index + 3
            val userinfoEnd = TextScan.runEnd(text, userinfoStart) {
                it != '/' && it != '@' && !TextScan.isSpace(it)
            }
            (userinfoEnd + 1 to "://$MASK@").takeIf {
                text.startsWith("://", index) &&
                    userinfoEnd > userinfoStart && userinfoEnd < text.length &&
                    text[userinfoEnd] == '@'
            }
        }

    // 第六遍：邮箱。域名段贪婪回退到最后一个能带出两字母以上尾缀的点。
    private fun maskEmails(text: String): String =
        TextScan.splice(text) { index ->
            val localEnd = TextScan.runEnd(text, index) {
                TextScan.isAlnum(it) || it in "._%+-"
            }
            val emailEnd = emailEndAt(text, localEnd)
            (emailEnd to MASK).takeIf { localEnd > index && emailEnd > index }
        }

    /** 本地段结束（@ 处）起的邮箱结束下标；形态不成立返回 -1 */
    private fun emailEndAt(text: String, localEnd: Int): Int {
        val domainStart = localEnd + 1
        val domainEnd = TextScan.runEnd(text, domainStart) {
            TextScan.isAlnum(it) || it == '.' || it == '-'
        }
        val dot = (domainEnd - 1 downTo domainStart + 1).firstOrNull { at ->
            text[at] == '.' &&
                TextScan.runEnd(text, at + 1) { it in 'a'..'z' || it in 'A'..'Z' } -
                (at + 1) >= 2
        }
        val valid = localEnd < text.length && text[localEnd] == '@'
        return dot?.takeIf { valid }?.let { at ->
            TextScan.runEnd(text, at + 1) { it in 'a'..'z' || it in 'A'..'Z' }
        } ?: -1
    }

    // 第七遍：手机号。前后都不是数字才算（长数字串里的一段不误伤）。
    private fun maskPhones(text: String): String =
        TextScan.splice(text) { index ->
            (index + 11 to MASK).takeIf { isPhoneAt(text, index) }
        }

    private fun isPhoneAt(text: String, start: Int): Boolean =
        start + 11 <= text.length &&
            text[start] == '1' && text[start + 1] in '3'..'9' &&
            (start == 0 || !TextScan.isDigit(text[start - 1])) &&
            (start + 11 >= text.length || !TextScan.isDigit(text[start + 11])) &&
            (start + 2 until start + 11).all { TextScan.isDigit(text[it]) }
}
