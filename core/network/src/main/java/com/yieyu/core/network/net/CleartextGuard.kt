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
    fun shouldBlock(isHttps: Boolean, allowCleartext: Boolean): Boolean = !isHttps && !allowCleartext

    /** 给人看的一句话：说明被拦的原因和怎么放行 */
    fun explain(url: String): String =
        "已拦截明文 http 请求：$url\n" +
            "原因：http 不加密，直链可能被替换（听到的就不是你点的那首歌）。\n" +
            "如果你用的是自建网关且没有证书：设置 → 解析服务 → 打开「允许明文 http」。"
}

/** OkHttp 拦截器：把 [CleartextPolicy] 接进真实请求链 */
class CleartextGuardInterceptor(
    private val allowCleartext: () -> Boolean,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (!CleartextPolicy.shouldBlock(url.isHttps, allowCleartext())) return chain.proceed(request)
        throw IOException(CleartextPolicy.explain(url.toString()))
    }
}
