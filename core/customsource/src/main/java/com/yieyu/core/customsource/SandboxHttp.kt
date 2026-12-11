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

    /**
     * 云元数据端点（规范化后的形态）：AWS/GCP/Azure 链路本地、阿里云、
     * ECS 任务元数据、AWS IMDS IPv6。对手机毫无正当用途，整组封禁。
     * IPv6 写展开形态，与 [canonicalHost] 的输出对齐。
     */
    private val BLOCKED_HOSTS = setOf(
        "169.254.169.254",
        "169.254.170.2",
        "100.100.100.200",
        "metadata.google.internal",
        "fd00:ec2:0:0:0:0:0:254",
    )

    /** 校验并归一请求；不合规抛 [CustomSourceException]，文案直接回给脚本与用户 */
    fun validate(request: SandboxRequest, allowCleartext: Boolean): SandboxRequest {
        val url = request.url.trim()
        val uri = runCatching { java.net.URI(url) }.getOrNull()
            ?: throw CustomSourceException("脚本请求的地址不合法：${url.take(120)}")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw CustomSourceException("脚本只能发 http/https 请求，已拒绝 ${scheme ?: "未知协议"} 地址")
        }
        if (uri.userInfo != null) throw CustomSourceException("脚本请求地址不许带 userinfo")
        // authority 为空（如 https:///path-only）必须拒绝：OkHttp 会宽容地
        // 把 path-only 当主机名解析放行。异形 IP 的 authority 非空，不受影响。
        if (uri.authority.isNullOrEmpty()) {
            throw CustomSourceException("脚本请求的地址没有主机名")
        }
        // 以 OkHttp 实际要连的 URL 为准解析（它过不了的地址执行层也发不出去，
        // 在这里给出人话而不是让 builder.url 抛裸 IllegalArgumentException）。
        // 注意 java.net.URI 对 169.254.43518 这类异形 IP 的 host 为 null，
        // 不能拿它当主机存在性的判据。
        val httpUrl = url.toHttpUrlOrNull()
            ?: throw CustomSourceException("脚本请求的地址不合法：${url.take(120)}")
        if (httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty()) {
            throw CustomSourceException("脚本请求地址不许带 userinfo")
        }
        val host = httpUrl.host
        if (host.isBlank()) throw CustomSourceException("脚本请求的地址没有主机名")
        // 封禁判定必须看规范化后的主机。OkHttp 只规范化大小写/IDN/百分号
        // 编码，inet_aton 异形 IP（0xA9FEA9FE / 169.254.43518 / 八进制）
        // 它原样当主机名交给系统解析器，解析器再按 inet_aton 语义还原成
        // 被封地址——只比对 OkHttp 的 host 字符串会被绕过，必须自己还原。
        if (canonicalHost(host) in BLOCKED_HOSTS) {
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

    /**
     * 主机规范化：小写、Unicode 点号归一、去尾随点，再把 inet_aton 异形
     * IPv4 与 IPv4 映射/兼容 IPv6 还原成点分十进制，普通 IPv6 展开。
     * 全数字段但超出 inet_aton 合法范围的直接拒绝——这类地址各解析器
     * 语义不一致，留着就是绕过面。
     */
    private fun canonicalHost(rawHost: String): String {
        var host = rawHost.lowercase()
            .replace('。', '.').replace('．', '.').replace('｡', '.')
            .trimEnd('.')
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length - 1)
        }
        if (':' in host) return canonicalIpv6(host)
        return inetAton(host) ?: host
    }

    /** inet_aton 语义还原；非全数字段返回 null（普通主机名），非法数字形抛错 */
    private fun inetAton(host: String): String? {
        val parts = host.split('.')
        val values = parts.map { parseAtonPart(it) ?: return null }
        if (values.size > 4) {
            throw CustomSourceException("脚本请求的目标地址已被沙箱拒绝")
        }
        // 前 n-1 段各占一字节，末段占剩余字节（169.254.43518 的末段占两字节）
        val lastMax = (1L shl (8 * (5 - values.size))) - 1
        if (values.dropLast(1).any { it > 255 } || values.last() > lastMax) {
            throw CustomSourceException("脚本请求的目标地址已被沙箱拒绝")
        }
        var address = values.last()
        values.dropLast(1).forEachIndexed { index, value ->
            address = address or (value shl (8 * (3 - index)))
        }
        return (3 downTo 0).joinToString(".") { ((address shr (8 * it)) and 0xFF).toString() }
    }

    /** inet_aton 单段：0x 十六进制、前导 0 八进制、其余十进制；非数字段返回 null */
    private fun parseAtonPart(part: String): Long? {
        if (part.isEmpty()) return null
        return when {
            part.startsWith("0x") -> part.substring(2)
                .takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() || c in 'a'..'f' } }
                ?.toLongOrNull(16)
            part.length > 1 && part[0] == '0' && part.all { it.isDigit() } ->
                // 08/09 八进制读不出时部分解析器按十进制读，两种读法都不能漏
                part.toLongOrNull(8) ?: part.toLongOrNull(10)
            part.all { it.isDigit() } -> part.toLongOrNull(10)
            else -> null
        }
    }

    /** IPv6 展开规范化；映射/兼容形态还原成内嵌 IPv4 再比对封禁表 */
    private fun canonicalIpv6(host: String): String {
        val groups = expandIpv6(host)
            ?: throw CustomSourceException("脚本请求的目标地址已被沙箱拒绝")
        val embeddedV4 = when {
            groups.take(5).all { it == 0 } && groups[5] == 0xFFFF ->
                (groups[6] shl 16) or groups[7]
            groups.take(6).all { it == 0 } && (groups[6] != 0 || groups[7] > 1) ->
                (groups[6] shl 16) or groups[7]
            else -> null
        }
        if (embeddedV4 != null) {
            return (3 downTo 0).joinToString(".") {
                ((embeddedV4 shr (8 * it)) and 0xFF).toString()
            }
        }
        return groups.joinToString(":") { it.toString(16) }
    }

    private fun expandIpv6(host: String): List<Int>? {
        val halves = host.split("::")
        if (halves.size > 2) return null
        fun parseSide(side: String): List<Int>? {
            if (side.isEmpty()) return emptyList()
            val groups = mutableListOf<Int>()
            val segments = side.split(':')
            segments.forEachIndexed { index, segment ->
                if ('.' in segment) {
                    // 末段内嵌点分 IPv4，占两组；只允许出现在整个地址末尾
                    if (index != segments.lastIndex) return null
                    val v4 = inetAton(segment) ?: return null
                    val bytes = v4.split('.').map { it.toInt() }
                    groups += (bytes[0] shl 8) or bytes[1]
                    groups += (bytes[2] shl 8) or bytes[3]
                } else {
                    if (segment.isEmpty() || segment.length > 4 ||
                        !segment.all { it.isDigit() || it in 'a'..'f' }
                    ) {
                        return null
                    }
                    groups += segment.toInt(16)
                }
            }
            return groups
        }
        val head = parseSide(halves[0]) ?: return null
        if (halves.size == 1) return head.takeIf { it.size == 8 }
        val tail = parseSide(halves[1]) ?: return null
        val missing = 8 - head.size - tail.size
        if (missing < 1) return null
        return head + List(missing) { 0 } + tail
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
            // 重定向每一跳过同一套准入：只查首跳的话，公网地址 302 到
            // 元数据端点就能绕过封禁。网络拦截器在每一跳（含首跳）都跑。
            .addNetworkInterceptor { chain ->
                SandboxHttpPolicy.validate(
                    SandboxRequest(url = chain.request().url.toString()),
                    allowCleartext(),
                )
                chain.proceed(chain.request())
            }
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
                        // 响应头名统一小写回给脚本：HTTP 头名大小写不敏感，
                        // 服务端回 X-From 还是 x-from 不该让脚本查不到
                        headers = response.headers.toMap()
                            .mapKeys { (name, _) -> name.lowercase() },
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
