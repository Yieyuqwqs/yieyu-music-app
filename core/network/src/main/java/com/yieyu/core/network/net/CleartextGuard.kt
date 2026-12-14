package com.yieyu.core.network.net

import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.CleartextGuard
import com.yieyu.core.domain.util.CleartextPolicy
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response

/** 明文 http 守卫的拦截器层策略本体在 domain 的 [CleartextPolicy]，
 * 与 player 直链播放共用同一口径：本机/局域网 http 自动放行，公网 http 默认拦。 */

/** 原始请求的主机名标记：重定向后靠它判断「是不是换了主机」 */
class OriginalHostTag(val host: String)

/** OkHttp 拦截器：把 [CleartextPolicy] 接进真实请求链，并管住重定向。 */
class CleartextGuardInterceptor(
    private val allowCleartext: () -> Boolean,
    private val keyHeader: () -> String = { "" },
) : Interceptor, CleartextGuard {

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
