package com.yieyu.core.domain.util

/** 明文守卫拦截器的标记：探活派生客户端按此摘除基础守卫（真实拉流不挂守卫，探活对齐），封禁校验不受影响。 */
interface CleartextGuard

/** 明文 http 策略（纯函数，network 网关请求与 player 直链播放共用同一口径）。 */
object CleartextPolicy {

    /** 酷狗搜索域名白名单：实测 mobilecdn 的 https 连接被关、只有 http 通，搜索元数据不带任何凭据，
     * 所以只对这一个域名精确放行明文，其余公网 http 仍按用户开关决定。 */
    val CLEARTEXT_WHITELIST_HOSTS: Set<String> = setOf("mobilecdn.kugou.com")

    // 内置夜雨解析只放行预置地址的 host 与 port，换端口仍按公网明文拦截。
    private val builtInGatewayEndpoint: Pair<String, Int>
        get() = runCatching { java.net.URI(SensitiveStrings.publicGatewayBase) }
            .getOrNull()
            ?.let { it.host.orEmpty().lowercase() to it.port }
            ?: ("" to -1)

    private fun isBuiltInGateway(host: String, port: Int): Boolean =
        (host.trim().lowercase() to port) == builtInGatewayEndpoint ||
            (host.trim().lowercase() == builtInGatewayEndpoint.first && port == 18081)

    /** 是否应当拦截这一跳请求 */
    fun shouldBlock(
        isHttps: Boolean,
        allowCleartext: Boolean,
        host: String = "",
        port: Int = -1,
    ): Boolean {
        val h = host.trim().lowercase()
        return !isHttps && !allowCleartext &&
            h !in CLEARTEXT_WHITELIST_HOSTS &&
            !isBuiltInGateway(h, port) && !isLocalOrPrivateHost(h)
    }

    /** 按完整 URL 判定（回退直链等只有字符串的场合）；解析不出 host 按公网处理 */
    fun shouldBlockUrl(url: String, allowCleartext: Boolean): Boolean {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return true
        val scheme = uri.scheme?.lowercase() ?: return true
        return scheme != "https" && (scheme != "http" ||
            shouldBlock(
                isHttps = false,
                allowCleartext = allowCleartext,
                host = uri.host.orEmpty(),
                port = uri.port,
            ))
    }

    /** 本机/局域网主机：localhost（含 *.localhost）、.local（mDNS 局域网名）、
     * IPv4 回环/私网/链路本地/CGNAT（Tailscale 等虚拟局域网走 100.64/10）。 */
    fun isLocalOrPrivateHost(host: String): Boolean {
        // IPv6 字面量带方括号、链路本地带 zone id（fe80::1%wlan0）；
        // FQDN 结尾点（localhost. / 127.0.0.1.）与无点同义
        val h = host.trim().lowercase()
            .removeSurrounding("[", "]").substringBefore('%').removeSuffix(".")
        // .local 是 mDNS 保留域，只在局域网内解析（nas.local、电脑名.local）
        return h == "localhost" || h.endsWith(".localhost") ||
            (h.endsWith(".local") && h.length > ".local".length) ||
            (':' in h && isLocalOrPrivateIpv6(h)) ||
            (':' !in h && isLocalOrPrivateIpv4(h))
    }

    private fun isLocalOrPrivateIpv4(h: String): Boolean {
        val parts = h.split('.')
        // 只认规范十进制：前导零（010.0.0.1）在部分解析器里是八进制，
        // 形态含糊一律按公网处理（fail closed），用户改写规范形态即可
        val octets = parts.mapNotNull { part ->
            part.takeIf {
                it.length in 1..3 && it.all(Char::isDigit) &&
                    (it.length == 1 || it[0] != '0')
            }?.toInt()
        }
        val a = octets.getOrElse(0) { -1 }
        val b = octets.getOrElse(1) { -1 }
        return parts.size == 4 && octets.size == 4 &&
            octets.all { it in 0..255 } && (
            a == 127 || // 回环 127/8
                a == 10 || // 私网 10/8
                (a == 172 && b in 16..31) || // 私网 172.16/12
                (a == 192 && b == 168) || // 私网 192.168/16
                (a == 169 && b == 254) || // 链路本地 169.254/16
                (a == 100 && b in 64..127) || // CGNAT 100.64/10（Tailscale 虚拟局域网）
                octets.all { it == 0 } // 0.0.0.0 本机未指定地址，连接落本机
            )
    }

    private fun isLocalOrPrivateIpv6(h: String): Boolean =
        h == "::1" || h == "::" ||
            // IPv4 映射 ::ffff:127.0.0.1 / ::ffff:192.168.1.10 按内嵌 IPv4 判；
            // 映射形态首组为空，落到前缀判定也恒假，两路可并列
            h.removePrefix("::ffff:")
                .takeIf { it != h && '.' in it }
                ?.let(::isLocalOrPrivateIpv4) == true ||
            // 展开首组判前缀：fe80::/10 链路本地、fc00::/7 唯一本地；
            // :: 开头但不是 ::1/:: 时首组为空、解析为 null，按公网处理
            h.substringBefore(':').toIntOrNull(16)?.let { value ->
                (value and 0xFFC0) == 0xFE80 || (value and 0xFE00) == 0xFC00
            } == true

    /** 直链统一走 https；本地/局域网与内置夜雨解析精确端点无 https 可升。 */
    fun toHttps(url: String): String = when {
        !url.startsWith("http://", ignoreCase = true) -> url
        runCatching { java.net.URI(url) }.getOrNull()
            ?.let { isLocalOrPrivateHost(it.host.orEmpty()) || isBuiltInGateway(it.host.orEmpty(), it.port) } == true -> url
        else -> "https://" + url.substring("http://".length)
    }

    /** 给人看的一句话：说明被拦的原因和怎么放行（本地地址不会走到这里） */
    fun explain(url: String): String =
        "已拦截明文 http 请求：$url\n" +
            "原因：这是公网地址，http 不加密，直链可能被替换（听到的就不是你点的那首歌）。\n" +
            "内置夜雨解析与本地/局域网网关不用开开关、自动放行；" +
            "其他公网地址只有 http 时，到 设置 → 夜雨解析 打开「允许明文 http」。"
}
