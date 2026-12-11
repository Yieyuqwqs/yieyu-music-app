package com.yieyu.core.network.net

import com.yieyu.core.domain.util.SecurityState
import okhttp3.Interceptor
import okhttp3.Response

/**
 * 防篡改降级的唯一收口：自检确凿检出重打包/注入时
 * （[SecurityState.compromised]），所有出站请求摘掉凭据头。
 *
 * 为什么收在这里：全 App 只有一台 OkHttpClient（NetworkModule），
 * 平台 cookie、网关密钥头、Authorization 全从它出。逐个调用点
 * 判断迟早漏一处，拦截器一处判断全覆盖——包括重定向的每一跳
 * （挂 application + network 两层，与 CleartextGuard 同理：
 * 只挂一层，跨 host 重定向新加的头就绕过去了）。
 *
 * 降级不是封杀：匿名搜索/播放照常，只是登录态与网关密钥不再
 * 发出。被注入的进程里凭据发出即可能被截获；正常用户永远
 * 走不到这条分支（触发条件见 SecurityState 的口径）。
 */
class CredentialGuardInterceptor(
    private val keyHeader: () -> String = { "" },
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!SecurityState.compromised) return chain.proceed(request)
        val builder = request.newBuilder()
            .removeHeader("Cookie")
            .removeHeader("Authorization")
        keyHeader().takeIf { it.isNotBlank() }?.let { builder.removeHeader(it) }
        return chain.proceed(builder.build())
    }
}
