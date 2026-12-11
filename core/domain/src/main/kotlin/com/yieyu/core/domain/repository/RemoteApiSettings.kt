package com.yieyu.core.domain.repository

/**
 * 解析服务的运行时配置（优先于 BuildConfig 默认值）。
 *
 * 只有一套凭据：[apiKey] 网关密钥（自建 LX-Source 用 [DEFAULT_KEY_HEADER] 头；
 * IKUN 系不需要）。本 App 没有授权/激活系统。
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
     * 是否允许明文 http（**默认 false**）。
     *
     * 为什么默认关：解析服务返回的音频直链若走 http，中间人可替换成任意内容，
     * 用户听到的就不是他点的歌了。自建网关常常没有证书，所以给开关，
     * 但必须由用户显式打开（开关文案里写明风险）。
     */
    fun allowCleartext(): Boolean = false

    /** 保存明文开关 */
    fun updateAllowCleartext(value: Boolean) = Unit

    companion object {
        /** LX-Source 网关认的密钥请求头名（IKUN 系不需要）；设置页占位符与网络层回落共用 */
        const val DEFAULT_KEY_HEADER = "X-Request-Key"
    }
}
