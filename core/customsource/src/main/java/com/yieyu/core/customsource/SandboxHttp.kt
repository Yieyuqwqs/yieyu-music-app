package com.yieyu.core.customsource

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 脚本发起的一次 HTTP 请求（已由 shim 归一成 JSON 再解析到这里） */
data class SandboxRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    /** body 是 base64 编码的二进制时为 true */
    val bodyBase64: Boolean = false,
    val timeoutMs: Long = SandboxLimits.DEFAULT_REQUEST_TIMEOUT_MS,
)

/** 回给脚本的响应：bodyText 是原文，脚本侧按 JSON 能解析就解析（落雪约定） */
data class SandboxResponse(
    val statusCode: Int,
    val statusMessage: String,
    val headers: Map<String, String>,
    val bodyText: String,
    /** body 不是合法 UTF-8 时的 base64 兜底（脚本侧转 Uint8Array） */
    val bodyBase64: String? = null,
)

/** 脚本网络能力的唯一出口；单测用假实现注入 mock 响应 */
interface SandboxHttpExecutor {
    suspend fun execute(request: SandboxRequest): SandboxResponse
}

/**
 * 请求准入策略（纯函数，可单测）。
 *
 * 原则：脚本只能发 http/https；明文 http 与全 App 同一把锁——用户在
 * 设置里显式允许明文才放行（allowCleartext 由宿主注入，脚本改不了）。
 * 账号 cookie 永不注入：执行器不挂 CookieJar，脚本自己写的 Cookie 头
 * 是它自带的数据（比如用户填进脚本的平台 cookie），与 App 账号无关。
 * 局域网地址不拦：自建网关是正经用法，风险在导入页明示；只拦云元数据
 * 这类对手机毫无正当用途的地址。
 */
object SandboxHttpPolicy {

    private val ALLOWED_METHODS = setOf("GET", "POST", "PUT", "DELETE", "HEAD", "PATCH")

    /** 这些头由 HTTP 栈自己管，脚本写了只会造成请求走私式的不一致 */
    private val FORBIDDEN_HEADERS = setOf(
        "host", "content-length", "connection", "transfer-encoding",
        "keep-alive", "te", "trailer", "upgrade", "proxy-authorization",
    )

    private val BLOCKED_HOSTS = setOf("169.254.169.254", "metadata.google.internal")

    /** 校验并归一请求；不合规抛 [CustomSourceException]，文案直接回给脚本与用户 */
    fun validate(request: SandboxRequest, allowCleartext: Boolean): SandboxRequest {
        val url = request.url.trim()
        val uri = runCatching { java.net.URI(url) }.getOrNull()
            ?: throw CustomSourceException("脚本请求的地址不合法：${url.take(120)}")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw CustomSourceException("脚本只能发 http/https 请求，已拒绝 ${scheme ?: "未知协议"} 地址")
        }
        val host = uri.host?.lowercase()
        if (host.isNullOrBlank()) throw CustomSourceException("脚本请求的地址没有主机名")
        if (uri.userInfo != null) throw CustomSourceException("脚本请求地址不许带 userinfo")
        // 封禁判定必须看规范化后的主机：尾随点（metadata.google.internal.）
        // 与 inet_aton 异形 IP（0xA9FEA9FE / 169.254.43518）都会被 OkHttp
        // 规范化成被封地址，只比对原始字符串会被绕过
        val canonicalHost = url.toHttpUrlOrNull()?.host?.removeSuffix(".") ?: host.removeSuffix(".")
        if (canonicalHost in BLOCKED_HOSTS) {
            throw CustomSourceException("脚本请求的目标地址已被沙箱拒绝")
        }
        if (scheme == "http" && !allowCleartext) {
            throw CustomSourceException(
                "已拦截脚本的明文 http 请求（$host）：如确需使用，" +
                    "到设置里打开「允许明文 http」",
            )
        }
        val method = request.method.trim().uppercase().ifBlank { "GET" }
        if (method !in ALLOWED_METHODS) {
            throw CustomSourceException("脚本请求方法 $method 不在沙箱允许范围")
        }
        val bodyBytes = request.body?.toByteArray(Charsets.UTF_8)?.size ?: 0
        if (bodyBytes > SandboxLimits.MAX_REQUEST_BODY_BYTES) {
            throw CustomSourceException("脚本请求体太大（上限 ${SandboxLimits.MAX_REQUEST_BODY_BYTES / 1024}KB）")
        }
        val headers = request.headers.entries
            .filter { (name, _) -> name.trim().lowercase() !in FORBIDDEN_HEADERS }
            .associate { (name, value) -> name.trim() to value }
            .filterKeys { it.isNotEmpty() }
        return request.copy(
            url = url,
            method = method,
            headers = headers,
            timeoutMs = request.timeoutMs.coerceIn(1_000L, SandboxLimits.MAX_REQUEST_TIMEOUT_MS),
        )
    }
}

/**
 * OkHttp 执行器。注入的是全 App 共用的客户端——明文守卫拦截器挂在它
 * 上面，每一跳重定向都查，脚本绕不过；这里再叠加响应限长与超时钳制。
 * 不挂 CookieJar：App 的平台账号 cookie 不会、也不能流进脚本请求。
 */
class OkHttpSandboxExecutor(
    private val client: OkHttpClient,
    private val allowCleartext: () -> Boolean,
) : SandboxHttpExecutor {

    override suspend fun execute(request: SandboxRequest): SandboxResponse {
        val checked = SandboxHttpPolicy.validate(request, allowCleartext())
        val builder = Request.Builder().url(checked.url)
        var hasUserAgent = false
        for ((name, value) in checked.headers) {
            if (name.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
            try {
                builder.header(name, value)
            } catch (e: IllegalArgumentException) {
                throw CustomSourceException("脚本请求头不合法：$name")
            }
        }
        if (!hasUserAgent) builder.header("User-Agent", DEFAULT_USER_AGENT)
        val bodyText = checked.body
        if (checked.method == "GET" || checked.method == "HEAD") {
            builder.method(checked.method, null)
        } else {
            val bytes = when {
                bodyText == null -> ByteArray(0)
                checked.bodyBase64 -> runCatching {
                    java.util.Base64.getMimeDecoder().decode(bodyText)
                }.getOrElse { throw CustomSourceException("脚本请求体的 base64 解不开") }
                else -> bodyText.toByteArray(Charsets.UTF_8)
            }
            val contentType = checked.headers.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.toMediaTypeOrNull()
            builder.method(checked.method, bytes.toRequestBody(contentType))
        }
        val callClient = client.newBuilder()
            .callTimeout(checked.timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(minOf(checked.timeoutMs, 10_000L), TimeUnit.MILLISECONDS)
            .readTimeout(checked.timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        return withContext(Dispatchers.IO) {
            try {
                callClient.newCall(builder.build()).execute().use { response ->
                    val source = response.body?.source()
                    val buffer = okio.Buffer()
                    var total = 0L
                    if (source != null) {
                        while (true) {
                            val read = source.read(buffer, READ_CHUNK)
                            if (read == -1L) break
                            total += read
                            if (total > SandboxLimits.MAX_RESPONSE_BYTES) {
                                throw CustomSourceException(
                                    "脚本请求的响应太大（上限 " +
                                        "${SandboxLimits.MAX_RESPONSE_BYTES / 1024 / 1024}MB），已中断",
                                )
                            }
                        }
                    }
                    val bytes = buffer.readByteArray()
                    val text = runCatching {
                        Charsets.UTF_8.newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                    }.getOrNull()
                    SandboxResponse(
                        statusCode = response.code,
                        statusMessage = response.message,
                        headers = response.headers.toMap(),
                        bodyText = text.orEmpty(),
                        bodyBase64 = if (text == null) {
                            java.util.Base64.getEncoder().encodeToString(bytes)
                        } else {
                            null
                        },
                    )
                }
            } catch (e: CustomSourceException) {
                throw e
            } catch (e: IOException) {
                throw CustomSourceException("脚本请求失败：${e.message ?: "网络错误"}")
            }
        }
    }

    private companion object {
        const val READ_CHUNK = 16L * 1024
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
