package com.yieyu.core.domain.repository

/**
 * 解析服务的运行时配置（优先于 BuildConfig 默认值）。
 *
 * 两套凭据，互不替代：
 * - [apiKey] 网关密钥（自建 LX-Source 用 [DEFAULT_KEY_HEADER] 头或 query；
 *   IKUN 系在卡密为空时作 authst 回退）。
 * - [gatewayCardKey] 网关卡密：IKUN 系 `authst` 字段的值，**只能由用户
 *   自己在设置里填**，应用不内置、不下发任何卡密值。
 */
interface RemoteApiSettings {
    fun baseUrl(): String
    fun apiKey(): String
    fun keyHeader(): String
    fun keyInQuery(): Boolean
    fun isCustomized(): Boolean
    fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean)
    fun reset()

    /**
     * 用户自填的网关卡密（IKUN 系请求体 `authst`）；未填返回空串，
     * 调用方此时回退 [apiKey]（兼容此前把卡密填进 API_KEY 的用户）。
     *
     * 存储要求（实现必须满足）：加密落盘（Keystore 支撑）、独立于普通
     * 偏好文件、不进备份、不进日志；只发往用户配置的解析网关请求体，
     * 绝不发往任何平台域名。
     */
    fun gatewayCardKey(): String = ""

    /** 保存网关卡密；空串 = 清除（回退 API_KEY） */
    fun updateGatewayCardKey(value: String) = Unit

    /**
     * 是否允许**公网**明文 http（**默认 false**）。
     *
     * 本机/局域网 http（127.0.0.1、localhost、192.168.x.x 等自建网关）
     * 自动放行、不看这个开关——流量不出本机/内网，没有公网中间人。
     * 开关只管公网：解析服务返回的音频直链若走公网 http，中间人可
     * 替换成任意内容，用户听到的就不是他点的歌了，所以公网明文必须
     * 由用户显式打开（开关文案里写明风险）。判定见 CleartextPolicy。
     */
    fun allowCleartext(): Boolean = false

    /** 保存明文开关 */
    fun updateAllowCleartext(value: Boolean) = Unit

    companion object {
        /** LX-Source 网关认的密钥请求头名（IKUN 系不需要）；设置页占位符与网络层回落共用 */
        const val DEFAULT_KEY_HEADER = "X-Request-Key"
    }
}
