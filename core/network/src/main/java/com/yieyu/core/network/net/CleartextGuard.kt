package com.yieyu.core.network.net

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response

/**
 * 明文 http 守卫（默认禁止，需用户在设置里显式打开）。
 *
 * 为什么需要它：Manifest 里 `usesCleartextTraffic="true"` 是为了支持自建网关
 * （很多人没有证书），但"能连"不等于"该默认允许"——解析服务返回的**音频直链**
 * 若走 http，中间人可以把整首歌替换掉，用户听到的就不是他点的那首。
 *
 * 两种做法与取舍：
 *   · 把 Manifest 改成 false → 自建 http 网关彻底用不了，用户只能自签证书
 *   · Manifest 保持 true + 代码层默认拦（本方案）：默认安全，需要时一键打开，
 *     拦截失败时给出**可操作**的错误文案，而不是一个干瘪的 "Failed to connect"
 *
 * 注意：这里只拦"我们的 OkHttp 客户端发出的请求"；外链跳转/系统下载器不经过它。
 */
object CleartextPolicy {
    /**
     * 是否应当拦截。
     *
     * 纯函数，便于单测——不碰 OkHttp、不碰 Android，任何 JVM 都能跑。
     */
    /**
     * 酷狗搜索域名白名单：实测 mobilecdn 的 https 连接被关、只有 http 通，
     * 搜索元数据不带任何凭据，所以只对这一个域名精确放行明文，
     * 其余 http 仍按用户开关决定。network_security_config.xml 里有对应条目。
     */
    val CLEARTEXT_WHITELIST_HOSTS: Set<String> = setOf("mobilecdn.kugou.com")

    fun shouldBlock(
        isHttps: Boolean,
        allowCleartext: Boolean,
        host: String = "",
    ): Boolean {
        if (isHttps || allowCleartext) return false
        return host.lowercase() !in CLEARTEXT_WHITELIST_HOSTS
    }

    /** 给人看的一句话：说明被拦的原因和怎么放行 */
    fun explain(url: String): String =
        "已拦截明文 http 请求：$url\n" +
            "原因：http 不加密，直链可能被替换（听到的就不是你点的那首歌）。\n" +
            "如果你用的是自建网关且没有证书：设置 → 解析服务 → 打开「允许明文 http」。"
}

/** 原始请求的主机名标记：重定向后靠它判断「是不是换了主机」 */
class OriginalHostTag(val host: String)

/**
 * OkHttp 拦截器：把 [CleartextPolicy] 接进真实请求链，并管住重定向。
 *
 * 同一个拦截器挂两遍（application + network）：
 * - application 层：给请求打上原始主机标记，并做第一次明文检查；
 * - network 层：**每一跳都跑**，所以 https→http 的降级重定向绕不过明文守卫
 *   （只挂 application 层时，拦截器只看得见最初那个 https 地址）。
 *
 * 跨 host 重定向时密钥不能跟着走：OkHttp 只会自动摘 Authorization，
 * 自定义的 X-Request-Key 和 ?key= 它不管。所以在这里摘掉密钥头与 query 里的 key；
 * 带 body 的请求（307/308 会原样重发）跨 host 直接拒绝，
 * 宁可报错也不能把请求体送到另一台主机。
 */
class CleartextGuardInterceptor(
    private val allowCleartext: () -> Boolean,
    private val keyHeader: () -> String = { "" },
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val url = request.url
        if (CleartextPolicy.shouldBlock(url.isHttps, allowCleartext(), url.host)) {
            throw IOException(CleartextPolicy.explain(url.toString()))
        }
        val original = request.tag(OriginalHostTag::class.java)
        if (original == null) {
            request = request.newBuilder().tag(OriginalHostTag::class.java, OriginalHostTag(url.host)).build()
        } else if (!original.host.equals(url.host, ignoreCase = true)) {
            if (request.body != null) {
                throw IOException("已拦截跨主机重定向：${original.host} → ${url.host}（请求体不能转发到另一台主机）")
            }
            val builder = request.newBuilder()
            builder.removeHeader(DEFAULT_KEY_HEADER)
            val configured = keyHeader().trim()
            if (configured.isNotEmpty()) builder.removeHeader(configured)
            if (url.queryParameter("key") != null) {
                builder.url(url.newBuilder().removeAllQueryParameters("key").build())
            }
            request = builder.build()
        }
        return chain.proceed(request)
    }

    private companion object {
        const val DEFAULT_KEY_HEADER = "X-Request-Key"
    }
}
