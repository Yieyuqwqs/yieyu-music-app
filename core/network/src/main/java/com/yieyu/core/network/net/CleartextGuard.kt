package com.yieyu.core.network.net

import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.CleartextGuard
import com.yieyu.core.domain.util.CleartextPolicy
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/** 明文 http 守卫的拦截器层策略本体在 domain 的 [CleartextPolicy]，
 * 与 player 直链播放共用同一口径：内置精确端点与本机/局域网放行，其他公网默认拦。 */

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
        CleartextPolicy.shouldBlock(url.isHttps, allowCleartext(), url.host, url.port)
            .takeIf { it }
            ?.let { throw IOException(CleartextPolicy.explain(url.toString())) }
        val original = request.tag(OriginalHostTag::class.java)
        // 请求变换候选：首访打标记 / 跨主机剥密钥 / 同主机原样
        request = listOf<() -> Request?>(
            {
                request.newBuilder()
                    .tag(OriginalHostTag::class.java, OriginalHostTag(url.host))
                    .build().takeIf { original == null }
            },
            {
                original?.takeUnless { it.host.equals(url.host, true) }
                    ?.let { tag ->
                        request.body?.let {
                            throw IOException(
                                "已拦截跨主机重定向：${tag.host} → ${url.host}" +
                                    "（请求体不能转发到另一台主机）",
                            )
                        }
                        val builder = request.newBuilder()
                        builder.removeHeader(
                            RemoteApiSettings.DEFAULT_KEY_HEADER,
                        )
                        keyHeader().trim().takeIf { it.isNotEmpty() }
                            ?.let { builder.removeHeader(it) }
                        url.queryParameter("key")?.let {
                            builder.url(
                                url.newBuilder()
                                    .removeAllQueryParameters("key").build(),
                            )
                        }
                        builder.build()
                    }
            },
            { request },
        ).firstNotNullOf { it() }
        return chain.proceed(request)
    }
}
