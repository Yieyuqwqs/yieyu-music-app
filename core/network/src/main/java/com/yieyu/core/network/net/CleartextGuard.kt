package com.yieyu.core.network.net

import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.CleartextPolicy
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response

/**
 * 明文 http 守卫的拦截器层（策略本体在 domain 的 [CleartextPolicy]，
 * 与 player 直链播放共用同一口径：本机/局域网 http 自动放行，
 * 公网 http 默认拦、用户打开「允许明文 http」才放行）。
 *
 * 为什么需要它：Manifest 里 `usesCleartextTraffic="true"` 是为了支持自建网关
 * （很多人没有证书），但"能连"不等于"该默认允许"——解析服务返回的**音频直链**
 * 若走公网 http，中间人可以把整首歌替换掉，用户听到的就不是他点的那首。
 * 本地网关（127.0.0.1:1101 这类）流量不出本机，不在此列，填了就该能连。
 *
 * 注意：这里只拦"我们的 OkHttp 客户端发出的请求"；外链跳转/系统下载器不经过它。
 */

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
            builder.removeHeader(RemoteApiSettings.DEFAULT_KEY_HEADER)
            val configured = keyHeader().trim()
            if (configured.isNotEmpty()) builder.removeHeader(configured)
            if (url.queryParameter("key") != null) {
                builder.url(url.newBuilder().removeAllQueryParameters("key").build())
            }
            request = builder.build()
        }
        return chain.proceed(request)
    }
}
