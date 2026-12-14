package com.yieyu.core.domain.util

/** 网络请求的默认常量。 */
object HttpDefaults {

    /** 抓公开接口与音频 CDN 用的 UA（桌面版 Chrome，移动端 UA 有些接口会拒） */
    const val USER_AGENT: String =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"

    /** 纯文本 MIME：诊断日志落盘、下载内容类型判定共用一份 */
    const val MIME_TEXT_PLAIN: String = "text/plain"

    /** JSON MIME：解析服务请求/响应、备份文件导出共用一份 */
    const val MIME_APPLICATION_JSON: String = "application/json"
}
