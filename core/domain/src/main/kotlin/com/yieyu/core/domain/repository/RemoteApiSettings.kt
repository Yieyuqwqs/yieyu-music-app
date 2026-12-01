package com.yieyu.core.domain.repository

/**
 * 解析服务的运行时配置（优先于 BuildConfig 默认值）。
 *
 * 这里刻意把**两种凭据分开**，因为它们在服务端是两回事：
 *
 * | 字段 | 是什么 | 用在哪 |
 * | --- | --- | --- |
 * | [apiKey] | 网关密钥（自建 LX-Source 用 `X-Request-Key`；IKUN 系不需要） | 请求头 / query |
 * | [authst] | **卡密**，IKUN 系用它换算取链权限 | `POST /app/getUrl` 的 body |
 *
 * 以前把 apiKey 直接塞进 authst，结果 QQ/酷狗/酷我一律 `403 卡密验证失败`。
 *
 * 默认实现让不关心卡密的实现类（比如单测假对象）不必全部重写。
 */
interface RemoteApiSettings {
    fun baseUrl(): String
    fun apiKey(): String
    fun keyHeader(): String
    fun keyInQuery(): Boolean
    fun isCustomized(): Boolean
    fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean)
    fun reset()

    /** 卡密（`authst`）；没有就返回空串。IKUN 系 QQ/酷狗/酷我 必需，网易云不需要 */
    fun authst(): String = ""

    /** 保存卡密 */
    fun updateAuthst(value: String) = Unit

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
}
