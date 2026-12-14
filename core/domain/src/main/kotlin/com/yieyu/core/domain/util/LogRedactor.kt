package com.yieyu.core.domain.util

/**
 * 日志脱敏：崩溃堆栈/诊断文本落盘与分享前统一过一遍。
 *
 * 堆栈里本不该有凭据，但异常 message 经常把请求头、直链 URL、
 * 平台 cookie 串原样带出来（OkHttp/解析层报错尤其如此）。
 * 策略是**按凭据形态抹值、保留键名与堆栈结构**：排查时看得出
 * 「带了 cookie 请求的哪一步挂了」，但拿不到 cookie 本身。
 *
 * 纯函数、无 Android 依赖，单测钉住每条规则（LogRedactorTest）。
 */
object LogRedactor {

    const val MASK = "[已脱敏]"

    /** 播放链路防御日志统一 tag（解析/播放器共用，logcat 按此过滤） */
    const val PLAYBACK_LOG_TAG = "yieyu-playback"

    /** 键名即凭据的键值对：`Cookie: a=b; c=d` / `apiKey=xxx` / `"token":"xxx"` */
    private val KEY_VALUE = Regex(
        "(?i)(cookie|set-cookie|authorization|x-request-key|api[_-]?key|" +
            // 网关卡密的各种键名：IKUN 请求体的 authst、设置项 gatewayCardKey/cardKey、中文「卡密」
            "authst|gateway[_-]?card[_-]?key|card[_-]?key|卡密|" +
            "access[_-]?token|refresh[_-]?token|id[_-]?token|token|password|passwd|" +
            "secret|session[_-]?id|music_u|qm_keyst|uin|p_skey|skey|csrf[_-]?token|qrsig|dfid|" +
            // 直链加密密钥：ekey/qmc2_ekey 是密钥材料，绝不进日志
            "qmc2[_-]?ekey|ekey)" +
            // 值可带 Bearer 前缀（Authorization: Bearer <jwt>）：必须连令牌
            // 一起抹，只抹掉 Bearer 一词会把令牌留在日志里。
            // 值用 tempered 写法在「&下一个参数名=」前停住：dfid/qrsig 这类
            // 登录参数出现在 URL 查询串里时，不能把 &quality=flac 等后续
            // 非敏感参数一并吞掉（排查时还要看）；值内孤立的 & 不受影响。
            // 分隔符含全角冒号：「卡密：xxx」这类中文日志同样要抹。
            "(\\s*[\"']?\\s*[:=：]\\s*[\"']?)(?:Bearer\\s+)?" +
            "((?:(?![&][A-Za-z0-9_-]+=)[^\\s\"',;}\\]])+)",
    )

    /** Cookie 头整行：值里有分号分隔的多段，上面只抹第一段，这里整行抹掉 */
    private val COOKIE_LINE = Regex(
        "(?im)^([ \\t]*(?:set-)?cookie[ \\t]*[:=][ \\t]*).+$",
    )

    /** Bearer 令牌（Authorization 值被单独打印时） */
    private val BEARER = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+")

    /** URL 查询串里的签名/令牌参数（音频直链的 sign/authkey 等） */
    private val URL_PARAM = Regex(
        "(?i)([?&](?:token|access_token|sign|signature|auth|authkey|authst|" +
            "gateway_card_key|card_key|cardkey|key|api_key|" +
            "cookie|session|expires|ossaccesskeyid|x-amz-signature|dfid|qrsig|uin|ekey|qmc2_ekey)=)([^&\\s\"']+)",
    )

    /** URL 内嵌账号密码：https://user:pass@host，整段 userinfo 抹掉 */
    private val URL_USERINFO = Regex("(?i)(://)[^/@\\s]+@")

    /** 邮箱与手机号：堆栈里出现多半是账号标识，一并抹掉 */
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val PHONE = Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = COOKIE_LINE.replace(text) { "${it.groupValues[1]}$MASK" }
        out = KEY_VALUE.replace(out) {
            "${it.groupValues[1]}${it.groupValues[2]}$MASK"
        }
        out = BEARER.replace(out, "Bearer $MASK")
        out = URL_PARAM.replace(out) { "${it.groupValues[1]}$MASK" }
        out = URL_USERINFO.replace(out) { "${it.groupValues[1]}$MASK@" }
        out = EMAIL.replace(out, MASK)
        out = PHONE.replace(out, MASK)
        return out
    }
}
