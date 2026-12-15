package com.yieyu.core.network.net

import android.util.Log
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.domain.util.SecurityState
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Interceptor
import okhttp3.Response

/** 防篡改降级的唯一收口：自检确凿检出重打包时（签名与预期指纹不符，[SecurityState.compromised]），
 * 所有出站请求摘掉凭据头。 */
class CredentialGuardInterceptor(
    private val keyHeader: () -> String = { "" },
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        SecurityState.compromised.takeIf { it }
            ?: return chain.proceed(request)
        // 摘头必须留痕（每进程一次）：真机上「登录失效/解析全灭」时， logcat 里能直接看到是这里摘的、
        // 为什么摘。只记 host 与原因，不记路径/查询串/任何头值，再过一遍脱敏兜底。
        loggedOnce.compareAndSet(false, true).takeIf { it }?.let {
            runCatching {
                Log.w(
                    TAG,
                    LogRedactor.redact(
                        "credential-guard stripping credential headers " +
                            "host=${request.url.host} reason=${SecurityState.reason}",
                    ),
                )
            }
        }
        val builder = request.newBuilder()
            .removeHeader("Cookie")
            .removeHeader("Authorization")
        keyHeader().takeIf { it.isNotBlank() }?.let { builder.removeHeader(it) }
        return chain.proceed(builder.build())
    }

    private companion object {
        const val TAG = "yieyu-security"

        /** 两个拦截器实例（application+network）共享：每进程只记一次 */
        val loggedOnce = AtomicBoolean(false)
    }
}
