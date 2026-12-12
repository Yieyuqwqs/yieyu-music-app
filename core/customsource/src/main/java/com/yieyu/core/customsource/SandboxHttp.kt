package com.yieyu.core.customsource

import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** 脚本发起的一次 HTTP 请求（已由 shim 归一成 JSON 再解析到这里） */
data class SandboxRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    /** body 是 base64 编码的二进制时为 true */
    val bodyBase64: Boolean = false,
    val timeoutMs: Long = SandboxLimits.DEFAULT_REQUEST_TIMEOUT_MS,
    /**
     * 响应体上限。默认是脚本请求的限额；宿主自己下载脚本（链接导入/
     * 更新）时放宽到导入原文上限——gz_/UTF-16 脚本原文可达脚本上限
     * 两倍，用脚本限额会在下载阶段误杀。脚本侧构造请求时不设此字段，
     * validate 再钳到导入上限封顶，脚本无从放大。
     */
    val maxResponseBytes: Long = SandboxLimits.MAX_RESPONSE_BYTES,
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
 * 账号 cookie 永不注入：执行器显式挂 NO_COOKIES（不依赖共享客户端
 * 当前恰好没挂 jar），脚本自己写的 Cookie 头是它自带的数据（比如
 * 用户填进脚本的平台 cookie），与 App 账号无关；跨源重定向时连这份
 * 自带 cookie 也剥掉，服务端一个 302 不能把脚本的平台 cookie 送到
 * 第三方主机。
 * 局域网地址不拦：自建网关是正经用法，风险在导入页明示；只拦云元数据
 * 这类对手机毫无正当用途的地址。封禁要看三层，少一层都有绕过：
 * 1. 主机名字面（异形 IP/映射 IPv6/NAT64 内嵌先还原再比对）；
 * 2. DNS 解析结果（公网域名解析到元数据 IP 是经典 rebinding，
 *    只查名字等于没查）；
 * 3. 重定向每一跳在发请求前查（OkHttp network 拦截器在建连之后才
 *    跑，靠它查等于先连上元数据端点再拒绝——所以执行器手动跟随
 *    重定向，逐跳先过本策略再发）。
 */
object SandboxHttpPolicy {

    private val ALLOWED_METHODS = setOf("GET", "POST", "PUT", "DELETE", "HEAD", "PATCH")

    /** 这些头由 HTTP 栈自己管，脚本写了只会造成请求走私式的不一致 */
    private val FORBIDDEN_HEADERS = setOf(
        "host", "content-length", "connection", "transfer-encoding",
        "keep-alive", "te", "trailer", "upgrade", "proxy-authorization",
        "proxy-connection",
    )

    /**
     * 云元数据端点（规范化后的形态）：AWS/GCP/Azure 链路本地、阿里云、
     * ECS/EKS 任务元数据、AWS IMDS IPv6、GCP 两个元数据主机名。
     * 对手机毫无正当用途，整组封禁。
     * IPv6 写展开形态，与 [canonicalHost] 的输出对齐。
     */
    private val BLOCKED_HOSTS = setOf(
        "169.254.169.254",
        "169.254.170.2",
        "169.254.170.23",
        "100.100.100.200",
        "metadata.google.internal",
        "metadata.google",
        "fd00:ec2:0:0:0:0:0:254",
    )

    /** 单请求 URL 长度上限：签名直链再长也远不到 32K，超了就是在塞数据 */
    private const val MAX_URL_CHARS = 32 * 1024

    /** 请求头数量/总字节上限：body 有限额，头不能是无限额的后门 */
    private const val MAX_HEADERS = 100
    private const val MAX_HEADER_BYTES = 64 * 1024

    private val HEADER_NAME = Regex("""^[!#${'$'}%&'*+\-.^_`|~0-9A-Za-z]+${'$'}""")

    /** 校验并归一请求；不合规抛 [CustomSourceException]，文案直接回给脚本与用户 */
    fun validate(request: SandboxRequest, allowCleartext: Boolean): SandboxRequest {
        val url = request.url.trim()
        if (url.length > MAX_URL_CHARS) {
            throw CustomSourceException("脚本请求的地址太长（上限 ${MAX_URL_CHARS / 1024}KB）")
        }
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
        return request.copy(
            url = url,
            method = method,
            headers = normalizeHeaders(request.headers),
            timeoutMs = request.timeoutMs.coerceIn(1_000L, SandboxLimits.MAX_REQUEST_TIMEOUT_MS),
            maxResponseBytes = request.maxResponseBytes
                .coerceIn(1L, SandboxLimits.MAX_IMPORTED_BYTES.toLong()),
        )
    }

    /**
     * 脚本交回的播放直链也要过同一套目标封禁：只查脚本「请求」的地址、
     * 不查它「返回」的地址，等于留了一条让播放器直连元数据端点的后门
     * （validatePlayUrl 只看 scheme/host 形态，不认识封禁表）。
     * 明文与否不在这里判：直链的明文守卫在播放层（共享客户端的
     * CleartextGuard 按用户设置拦），这里只封元数据/userinfo/异形主机。
     */
    fun validateReturnedUrl(url: String): String =
        validate(SandboxRequest(url = url), allowCleartext = true).url

    /**
     * DNS 解析结果封禁：名字看着无害、解析到元数据 IP 的域名在这里拦。
     * 执行器把本检查挂在 Dns 包装里，检查的正是 OkHttp 接下来要连的
     * 那组地址（同一组，不存在查完再解析一次的 TOCTOU 窗口）。
     * 任一地址命中整组拒绝——OkHttp 会逐个尝试，留一个就是留一条路。
     */
    fun checkResolvedAddresses(hostname: String, addresses: List<InetAddress>) {
        for (address in addresses) {
            if (canonicalAddress(address) in BLOCKED_HOSTS) {
                throw IOException("脚本请求的目标地址已被沙箱拒绝（$hostname）")
            }
        }
    }

    /**
     * 头归一：去禁头、大小写不敏感去重（后写胜出，与 OkHttp
     * builder.header 的替换语义一致——不去重的话 Content-Type 查到
     * 第一个、实际发出第二个，脚本和服务端看到的不是一回事）、
     * 名字/值形态与总量限额在这里一次查清，给人话而不是 builder 裸抛。
     */
    private fun normalizeHeaders(raw: Map<String, String>): Map<String, String> {
        val deduped = LinkedHashMap<String, Pair<String, String>>()
        for ((rawName, value) in raw) {
            val name = rawName.trim()
            if (name.isEmpty()) continue
            val lower = name.lowercase()
            if (lower in FORBIDDEN_HEADERS) continue
            if (!HEADER_NAME.matches(name)) {
                throw CustomSourceException("脚本请求头不合法：$name")
            }
            if (value.any { it == '\r' || it == '\n' || it == '\u0000' }) {
                throw CustomSourceException("脚本请求头不合法：$name")
            }
            deduped.remove(lower)
            deduped[lower] = name to value
        }
        if (deduped.size > MAX_HEADERS) {
            throw CustomSourceException("脚本请求头太多（上限 $MAX_HEADERS 个）")
        }
        val totalBytes = deduped.values.sumOf {
            it.first.toByteArray(Charsets.UTF_8).size +
                it.second.toByteArray(Charsets.UTF_8).size
        }
        if (totalBytes > MAX_HEADER_BYTES) {
            throw CustomSourceException("脚本请求头太大（上限 ${MAX_HEADER_BYTES / 1024}KB）")
        }
        return deduped.values.toMap()
    }

    /** InetAddress 规范化：映射/兼容/NAT64/6to4 内嵌 IPv4 先还原再比对 */
    private fun canonicalAddress(address: InetAddress): String {
        val bytes = address.address
        if (bytes.size == 4) return bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
        if (bytes.size != 16) return address.hostAddress.orEmpty().lowercase()
        val groups = (0 until 8).map {
            ((bytes[it * 2].toInt() and 0xFF) shl 8) or (bytes[it * 2 + 1].toInt() and 0xFF)
        }
        return canonicalIpv6Groups(groups)
    }

    /**
     * 主机规范化：小写、Unicode 点号归一、去尾随点，再把 inet_aton 异形
     * IPv4 与 IPv4 映射/兼容/翻译 IPv6 还原成点分十进制，普通 IPv6 展开。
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

    /**
     * inet_aton 单段：0x 十六进制、前导 0 八进制、其余十进制；非数字段
     * 返回 null。数字形但读不出的（溢出 Long、前导 0 带 8/9 的八/十进制
     * 歧义形）必须抛错拒绝而不是当主机名放行：7147006462 这种
     * 「元数据地址 + 2^32」在会截断的解析器里正好绕回被封地址，
     * 0169 这类歧义形各解析器读法不同，留着都是绕过面。
     */
    private fun parseAtonPart(part: String): Long? {
        if (part.isEmpty()) return null
        val rejected = { throw CustomSourceException("脚本请求的目标地址已被沙箱拒绝") }
        return when {
            part.startsWith("0x") -> {
                val digits = part.substring(2)
                if (digits.isEmpty() || !digits.all { it.isDigit() || it in 'a'..'f' }) {
                    null
                } else {
                    digits.toLongOrNull(16) ?: rejected()
                }
            }
            part.all { it.isDigit() } -> {
                if (part.length > 1 && part[0] == '0' && part.any { it == '8' || it == '9' }) {
                    rejected()
                }
                val radix = if (part.length > 1 && part[0] == '0') 8 else 10
                part.toLongOrNull(radix) ?: rejected()
            }
            else -> null
        }
    }

    /** IPv6 展开规范化；内嵌 IPv4 的各种翻译形态还原后再比对封禁表 */
    private fun canonicalIpv6(host: String): String {
        val groups = expandIpv6(host)
            ?: throw CustomSourceException("脚本请求的目标地址已被沙箱拒绝")
        return canonicalIpv6Groups(groups)
    }

    private fun canonicalIpv6Groups(groups: List<Int>): String {
        val embeddedV4 = when {
            // ::ffff:a.b.c.d 映射 / ::a.b.c.d 兼容
            groups.take(5).all { it == 0 } && groups[5] == 0xFFFF ->
                (groups[6] shl 16) or groups[7]
            groups.take(6).all { it == 0 } && (groups[6] != 0 || groups[7] > 1) ->
                (groups[6] shl 16) or groups[7]
            // ::ffff:0:a.b.c.d IPv4 翻译（SIIT）
            groups.take(4).all { it == 0 } && groups[4] == 0xFFFF && groups[5] == 0 ->
                (groups[6] shl 16) or groups[7]
            // 64:ff9b::a.b.c.d NAT64 well-known 前缀：Android 的 DNS64/NAT64
            // 环境里连这个字面地址就是连内嵌的 IPv4
            groups[0] == 0x64 && groups[1] == 0xFF9B &&
                groups.subList(2, 6).all { it == 0 } ->
                (groups[6] shl 16) or groups[7]
            // 2002:aabb:ccdd:: 6to4：内嵌 IPv4 在第 2、3 组
            groups[0] == 0x2002 -> (groups[1] shl 16) or groups[2]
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
 * 上面，脚本请求与其它请求同一把锁；但凭据面在这里收死，不靠共享
 * 客户端「当前恰好」的配置：NO_COOKIES + 无 authenticator + 无 cache，
 * 将来共享客户端挂了账号 CookieJar，脚本请求也沾不到。
 *
 * 重定向手动跟随（关掉 OkHttp 自动跟随）：自动跟随时 network 拦截器
 * 在建连之后才跑，302 到元数据端点会先把 TCP/TLS 连上再被拒；
 * 手动跟随每一跳先过 [SandboxHttpPolicy] 再发，跨源剥 Cookie/
 * Authorization，总超时跨跳共享（不是每跳重置一份）。
 */
class OkHttpSandboxExecutor(
    private val client: OkHttpClient,
    private val allowCleartext: () -> Boolean,
) : SandboxHttpExecutor {

    override suspend fun execute(request: SandboxRequest): SandboxResponse {
        val checked = SandboxHttpPolicy.validate(request, allowCleartext())
        var method = checked.method
        var headers = checked.headers
        var bodyBytes = encodeBody(checked)
        var currentUrl = checked.url
        // 总预算跨重定向跳共享：脚本给的 timeout 是「这次请求」的上限，
        // 不是「每一跳」的上限，否则 20 跳能把 15 秒拖成 5 分钟。
        val deadlineMs = System.currentTimeMillis() + checked.timeoutMs

        var hop = 0
        while (true) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0) {
                throw CustomSourceException("脚本请求超时（${checked.timeoutMs / 1000} 秒）")
            }
            val httpRequest = buildRequest(currentUrl, method, headers, bodyBytes)
            val call = hopClient(remainingMs).newCall(httpRequest)
            val outcome = executeCancellable(call) { response ->
                val location = response.header("Location")
                if (response.code in REDIRECT_CODES && !location.isNullOrBlank()) {
                    // 重定向跳的响应体不读（直接关闭）：限长/解码只对终跳
                    HopOutcome.Redirect(response.code, location)
                } else {
                    HopOutcome.Final(readResponse(response, checked.maxResponseBytes))
                }
            }
            when (outcome) {
                is HopOutcome.Final -> return outcome.response
                is HopOutcome.Redirect -> {
                    if (hop >= MAX_REDIRECTS) {
                        throw CustomSourceException("脚本请求重定向次数太多（上限 $MAX_REDIRECTS 次）")
                    }
                    hop++
                    val nextUrl = currentUrl.toHttpUrlOrNull()?.resolve(outcome.location)
                        ?: throw CustomSourceException("脚本请求重定向到的地址不合法")
                    // 每一跳发请求前过同一套准入（元数据/明文/userinfo），
                    // 这是手动跟随的全部意义，不许省。
                    val nextChecked = SandboxHttpPolicy.validate(
                        SandboxRequest(url = nextUrl.toString()),
                        allowCleartext(),
                    )
                    if (!sameOrigin(currentUrl.toHttpUrlOrNull(), nextUrl)) {
                        // 跨源（含 https→http 降级）：脚本自带的平台 cookie
                        // 与 Authorization 不跟着服务端 302 去第三方主机。
                        headers = headers.filterKeys {
                            !it.equals("Cookie", ignoreCase = true) &&
                                !it.equals("Authorization", ignoreCase = true)
                        }
                    }
                    if (outcome.code == 303 && method != "HEAD" ||
                        (outcome.code == 301 || outcome.code == 302) && method == "POST"
                    ) {
                        // 与浏览器/OkHttp 一致的方法改写：303（HEAD 除外）
                        // 与 301/302 的 POST 降为 GET 并丢弃请求体。
                        method = "GET"
                        bodyBytes = null
                        headers = headers.filterKeys {
                            !it.equals("Content-Type", ignoreCase = true) &&
                                !it.equals("Content-Length", ignoreCase = true)
                        }
                    }
                    currentUrl = nextChecked.url
                }
            }
        }
    }

    private sealed interface HopOutcome {
        data class Redirect(val code: Int, val location: String) : HopOutcome
        data class Final(val response: SandboxResponse) : HopOutcome
    }

    private fun sameOrigin(from: HttpUrl?, to: HttpUrl): Boolean =
        from != null && from.isHttps == to.isHttps && from.host == to.host && from.port == to.port

    private fun encodeBody(checked: SandboxRequest): ByteArray? {
        if (checked.method == "GET" || checked.method == "HEAD") return null
        val bodyText = checked.body
        val bytes = when {
            bodyText == null -> ByteArray(0)
            checked.bodyBase64 -> runCatching {
                java.util.Base64.getMimeDecoder().decode(bodyText)
            }.getOrElse { throw CustomSourceException("脚本请求体的 base64 解不开") }
            else -> bodyText.toByteArray(Charsets.UTF_8)
        }
        // validate 数的是编码后文本长度，解码后大小在这里再钉一次
        if (bytes.size > SandboxLimits.MAX_REQUEST_BODY_BYTES) {
            throw CustomSourceException("脚本请求体太大（上限 ${SandboxLimits.MAX_REQUEST_BODY_BYTES / 1024}KB）")
        }
        return bytes
    }

    private fun buildRequest(
        url: String,
        method: String,
        headers: Map<String, String>,
        bodyBytes: ByteArray?,
    ): Request {
        val builder = Request.Builder().url(url)
        var hasUserAgent = false
        for ((name, value) in headers) {
            if (name.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
            try {
                builder.header(name, value)
            } catch (e: IllegalArgumentException) {
                throw CustomSourceException("脚本请求头不合法：$name")
            }
        }
        if (!hasUserAgent) builder.header("User-Agent", DEFAULT_USER_AGENT)
        if (bodyBytes == null) {
            builder.method(method, null)
        } else {
            val contentType = headers.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.toMediaTypeOrNull()
            builder.method(method, bodyBytes.toRequestBody(contentType))
        }
        return builder.build()
    }

    /**
     * 每一跳的客户端：共享连接池/拦截器，但凭据与跟随策略收死。
     * DNS 包装查解析结果（rebinding），network 拦截器留作纵深防御
     * （它在建连后跑，挡不住连接本身，但能挡住任何漏过手动校验的路）。
     */
    private fun hopClient(remainingMs: Long): OkHttpClient {
        val delegateDns = client.dns
        return client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cache(null)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    delegateDns.lookup(hostname).also { addresses ->
                        SandboxHttpPolicy.checkResolvedAddresses(hostname, addresses)
                    }
            })
            .addNetworkInterceptor { chain ->
                SandboxHttpPolicy.validate(
                    SandboxRequest(url = chain.request().url.toString()),
                    allowCleartext(),
                )
                chain.proceed(chain.request())
            }
            .callTimeout(remainingMs, TimeUnit.MILLISECONDS)
            .connectTimeout(minOf(remainingMs, 10_000L), TimeUnit.MILLISECONDS)
            .readTimeout(remainingMs, TimeUnit.MILLISECONDS)
            .writeTimeout(remainingMs, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * 阻塞 execute + 协程取消联动：调用方超时取消时必须真断连接，
     * 否则 IO 线程与连接会挂到 callTimeout 才释放，几次取消就把
     * 解析通道的并发吃光。响应体读取也在取消联动范围内。
     */
    private suspend fun <T> executeCancellable(call: Call, block: (Response) -> T): T =
        withContext(Dispatchers.IO) {
            // 取消联动只能走 CancellableContinuation.invokeOnCancellation：
            // Job.invokeOnCompletion 默认只在 Job 最终完成时触发，而阻塞
            // execute 不返回 Job 就不完成，取消永远传不到 socket
            // （带 onCancelling 的重载是 coroutines 内部 API，不能用）。
            // 这里在 IO 线程上同步跑阻塞 execute，continuation 的取消
            // 回调从取消方线程触发 call.cancel() 断连接，execute 随即
            // 抛 IOException；continuation 已取消时结果直接丢弃，
            // 挂起点以 CancellationException 恢复。
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    val result = call.execute().use(block)
                    if (continuation.isActive) continuation.resume(result)
                } catch (e: CustomSourceException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                } catch (e: IOException) {
                    if (!continuation.isActive) return@suspendCancellableCoroutine
                    continuation.resumeWithException(
                        if (e is InterruptedIOException) {
                            CustomSourceException("脚本请求超时：${e.message ?: "网络超时"}")
                        } else {
                            CustomSourceException("脚本请求失败：${e.message ?: "网络错误"}")
                        },
                    )
                }
            }
        }

    private fun readResponse(response: Response, maxResponseBytes: Long): SandboxResponse {
        val body = response.body
        // 已知长度就超限的响应不必读一个字节（gzip 透明解压时长度为 -1，
        // 靠下面的流式计数兜底，解压后大小同样受限）
        if (body != null && body.contentLength() > maxResponseBytes) {
            throw CustomSourceException(
                "脚本请求的响应太大（上限 " +
                    "${maxResponseBytes / 1024 / 1024}MB），已中断",
            )
        }
        val source = body?.source()
        val buffer = okio.Buffer()
        var total = 0L
        if (source != null) {
            while (true) {
                val read = source.read(buffer, READ_CHUNK)
                if (read == -1L) break
                total += read
                if (total > maxResponseBytes) {
                    throw CustomSourceException(
                        "脚本请求的响应太大（上限 " +
                            "${maxResponseBytes / 1024 / 1024}MB），已中断",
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
        return SandboxResponse(
            statusCode = response.code,
            statusMessage = response.message,
            headers = combineHeaders(response),
            bodyText = text.orEmpty(),
            bodyBase64 = if (text == null) {
                java.util.Base64.getEncoder().encodeToString(bytes)
            } else {
                null
            },
        )
    }

    /**
     * 响应头归一：名字小写（服务端回 X-From 还是 x-from 不该让脚本
     * 查不到）；同名多值合并而不是后值覆盖前值——多个 Set-Cookie
     * 被 toMap 吞掉只剩最后一个，脚本的登录态维护直接断。
     * Set-Cookie 用换行分隔（值里本身有逗号，逗号分隔拆不回来），
     * 其余头按 HTTP 惯例逗号合并。
     */
    private fun combineHeaders(response: Response): Map<String, String> {
        val combined = LinkedHashMap<String, String>()
        val headers = response.headers
        for (index in 0 until headers.size) {
            val name = headers.name(index).lowercase()
            val value = headers.value(index)
            val previous = combined[name]
            combined[name] = when {
                previous == null -> value
                name == "set-cookie" -> previous + "\n" + value
                else -> "$previous, $value"
            }
        }
        return combined
    }

    private companion object {
        const val READ_CHUNK = 16L * 1024

        /** 与 OkHttp 自动跟随的上限一致（MAX_FOLLOW_UPS），不砍正常跳转链 */
        const val MAX_REDIRECTS = 20
        val REDIRECT_CODES = setOf(300, 301, 302, 303, 307, 308)
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
