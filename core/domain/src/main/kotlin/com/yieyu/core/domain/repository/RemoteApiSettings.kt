package com.yieyu.core.domain.repository

/** 夜雨解析外部网关配置：API URL 预填本机 127.0.0.1:1101，API KEY 用户填卡密。 */
interface RemoteApiSettings {
    fun baseUrl(): String
    fun apiKey(): String
    fun keyHeader(): String
    fun keyInQuery(): Boolean
    fun isCustomized(): Boolean
    fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean)
    fun reset()

    /** 用户自填的夜雨解析卡密；未填返回空串，调用方此时回退 [apiKey]。 */
    fun gatewayCardKey(): String = ""

    /** 保存夜雨解析卡密；空串 = 清除（回退 API_KEY） */
    fun updateGatewayCardKey(value: String) = Unit

    /** 是否允许公网明文 http（默认 false）。本机/局域网 http（127.0.0.1、localhost、
     * 192.168.x.x 等自建网关）自动放行、不看这个开关——流量不出本机/内网，没有公网中间人。 */
    fun allowCleartext(): Boolean = false

    /** 保存明文开关 */
    fun updateAllowCleartext(value: Boolean) = Unit

    companion object {
        /** LX-Source 网关认的密钥请求头名；设置页占位符与网络层回落共用 */
        val DEFAULT_KEY_HEADER: String get() = com.yieyu.core.domain.util.SensitiveStrings.gatewayKeyHeader
    }
}
