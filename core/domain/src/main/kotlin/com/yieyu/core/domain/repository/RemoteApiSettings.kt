package com.yieyu.core.domain.repository

/** 夜雨解析配置：默认内置公开服务，亲手填的自定义网关优先。 */
interface RemoteApiSettings {
    fun baseUrl(): String
    fun apiKey(): String
    fun keyHeader(): String
    fun keyInQuery(): Boolean
    fun isCustomized(): Boolean
    fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean)
    fun reset()

    /** 设置页只回显用户亲手填的地址，内置地址只作占位。 */
    fun customBaseUrl(): String = baseUrl().takeIf { isCustomized() }.orEmpty()

    /** 设置页只回显用户亲手填的密钥，内置 Token 永不进界面。 */
    fun customApiKey(): String = apiKey().takeIf { isCustomized() }.orEmpty()

    fun usesBuiltInGateway(): Boolean = !isCustomized()

    /** 用户自填的夜雨解析卡密；未填返回空串，调用方此时回退 [apiKey]。 */
    fun gatewayCardKey(): String = ""

    /** 保存夜雨解析卡密；空串 = 清除（回退 API_KEY） */
    fun updateGatewayCardKey(value: String) = Unit

    /** 是否允许其他公网明文 http。内置夜雨解析精确端点与本机/局域网自动放行。 */
    fun allowCleartext(): Boolean = false

    /** 保存明文开关 */
    fun updateAllowCleartext(value: Boolean) = Unit

    /** 是否允许自定义源脚本访问本地/局域网（默认关；本地网关玩法手动开） */
    fun allowScriptPrivateNetwork(): Boolean = false

    /** 保存脚本私网开关 */
    fun updateAllowScriptPrivateNetwork(value: Boolean) = Unit

    companion object {
        /** LX-Source 网关认的密钥请求头名；设置页占位符与网络层回落共用 */
        val DEFAULT_KEY_HEADER: String get() = com.yieyu.core.domain.util.SensitiveStrings.gatewayKeyHeader
    }
}
