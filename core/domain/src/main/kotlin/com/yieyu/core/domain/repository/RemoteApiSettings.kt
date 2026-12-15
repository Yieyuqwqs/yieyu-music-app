package com.yieyu.core.domain.repository

/** 解析服务的运行时配置（优先于 BuildConfig 默认值）。 */
interface RemoteApiSettings {
    fun baseUrl(): String
    fun apiKey(): String
    fun keyHeader(): String
    fun keyInQuery(): Boolean
    fun isCustomized(): Boolean
    fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean)
    fun reset()

    /** 用户自填的网关卡密（IKUN 系请求体 `authst`）；未填返回空串，
     * 调用方此时回退 [apiKey]（兼容此前把卡密填进 API_KEY 的用户）。 */
    fun gatewayCardKey(): String = ""

    /** 保存网关卡密；空串 = 清除（回退 API_KEY） */
    fun updateGatewayCardKey(value: String) = Unit

    /** 是否允许公网明文 http（默认 false）。本机/局域网 http（127.0.0.1、localhost、
     * 192.168.x.x 等自建网关）自动放行、不看这个开关——流量不出本机/内网，没有公网中间人。 */
    fun allowCleartext(): Boolean = false

    /** 保存明文开关 */
    fun updateAllowCleartext(value: Boolean) = Unit

    companion object {
        /** LX-Source 网关认的密钥请求头名（IKUN 系不需要）；设置页占位符与网络层回落共用 */
        val DEFAULT_KEY_HEADER: String get() = com.yieyu.core.domain.util.SensitiveStrings.gatewayKeyHeader
    }
}
