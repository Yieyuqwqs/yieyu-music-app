package com.yieyu.core.domain.util

/**
 * 明文 http 策略（纯函数，network 网关请求与 player 直链播放共用同一口径）。
 *
 * 口径：
 * - https 永不拦；
 * - **本机/局域网 http 自动放行**，不用用户开开关：自建 LX-Source 网关
 *   常见形态就是 `http://127.0.0.1:1101` 或电脑的局域网地址，这类地址
 *   没有公网中间人可言（流量不出本机/内网），再要求开开关只会让用户
 *   填了地址却连不上、还查不出为什么；
 * - 公网 http 默认拦，用户在设置里打开「允许明文 http」才放行：
 *   解析服务返回的音频直链若走公网 http，中间人可把整首歌替换掉。
 *
 * 主机判定只认**字面形态**（localhost / IP 字面量 / .local），不做 DNS
 * 解析：域名解析到内网地址（DNS rebinding 式）不在自动放行范围，
 * `127.0.0.1.evil.com`、`192.168.evil.com`、`localhost.evil.com`
 * 这类长得像内网的公网域名一律按公网处理。
 */
object CleartextPolicy {

    /**
     * 酷狗搜索域名白名单：实测 mobilecdn 的 https 连接被关、只有 http 通，
     * 搜索元数据不带任何凭据，所以只对这一个域名精确放行明文，
     * 其余公网 http 仍按用户开关决定。network_security_config.xml 里有对应条目。
     */
    val CLEARTEXT_WHITELIST_HOSTS: Set<String> = setOf("mobilecdn.kugou.com")

    /** 是否应当拦截这一跳请求 */
    fun shouldBlock(
        isHttps: Boolean,
        allowCleartext: Boolean,
        host: String = "",
    ): Boolean {
        if (isHttps || allowCleartext) return false
        val h = host.trim().lowercase()
        if (h in CLEARTEXT_WHITELIST_HOSTS) return false
        return !isLocalOrPrivateHost(h)
    }

    /** 按完整 URL 判定（回退直链等只有字符串的场合）；解析不出 host 按公网处理 */
    fun shouldBlockUrl(url: String, allowCleartext: Boolean): Boolean {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return true
        val scheme = uri.scheme?.lowercase() ?: return true
        if (scheme == "https") return false
        if (scheme != "http") return true
        return shouldBlock(isHttps = false, allowCleartext = allowCleartext, host = uri.host.orEmpty())
    }

    /**
     * 本机/局域网主机：localhost（含 *.localhost）、.local（mDNS 局域网名）、
     * IPv4 回环/私网/链路本地/CGNAT（Tailscale 等虚拟局域网走 100.64/10）、
     * IPv6 回环/链路本地/唯一本地，以及 IPv4 映射形态 ::ffff:a.b.c.d。
     */
    fun isLocalOrPrivateHost(host: String): Boolean {
        var h = host.trim().lowercase()
        if (h.isEmpty()) return false
        // IPv6 字面量带方括号、链路本地带 zone id（fe80::1%wlan0）
        h = h.removeSurrounding("[", "]").substringBefore('%')
        // FQDN 结尾点（localhost. / 127.0.0.1.）与无点同义
        h = h.removeSuffix(".")
        if (h == "localhost" || h.endsWith(".localhost")) return true
        // .local 是 mDNS 保留域，只在局域网内解析（nas.local、电脑名.local）
        if (h.endsWith(".local") && h.length > ".local".length) return true
        if (':' in h) return isLocalOrPrivateIpv6(h)
        return isLocalOrPrivateIpv4(h)
    }

    private fun isLocalOrPrivateIpv4(h: String): Boolean {
        val parts = h.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            // 只认规范十进制：前导零（010.0.0.1）在部分解析器里是八进制，
            // 形态含糊一律按公网处理（fail closed），用户改写规范形态即可
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part[0] == '0') return false
            if (!part.all { it.isDigit() }) return false
            part.toInt()
        }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets[0] to octets[1]
        return when {
            a == 127 -> true // 回环 127/8
            a == 10 -> true // 私网 10/8
            a == 172 && b in 16..31 -> true // 私网 172.16/12
            a == 192 && b == 168 -> true // 私网 192.168/16
            a == 169 && b == 254 -> true // 链路本地 169.254/16
            a == 100 && b in 64..127 -> true // CGNAT 100.64/10（Tailscale 虚拟局域网）
            octets.all { it == 0 } -> true // 0.0.0.0 本机未指定地址，连接落本机
            else -> false
        }
    }

    private fun isLocalOrPrivateIpv6(h: String): Boolean {
        if (h == "::1" || h == "::") return true
        // IPv4 映射 ::ffff:127.0.0.1 / ::ffff:192.168.1.10 按内嵌 IPv4 判
        val mapped = h.removePrefix("::ffff:")
        if (mapped != h && '.' in mapped) return isLocalOrPrivateIpv4(mapped)
        // 展开首组判前缀：fe80::/10 链路本地、fc00::/7 唯一本地
        val firstGroup = h.substringBefore(':')
        if (firstGroup.isEmpty()) return false // :: 开头但不是 ::1/::，是公网或非法形态
        val value = firstGroup.toIntOrNull(16) ?: return false
        return (value and 0xFFC0) == 0xFE80 || (value and 0xFE00) == 0xFC00
    }

    /** 给人看的一句话：说明被拦的原因和怎么放行（本地地址不会走到这里） */
    fun explain(url: String): String =
        "已拦截明文 http 请求：$url\n" +
            "原因：这是公网地址，http 不加密，直链可能被替换（听到的就不是你点的那首歌）。\n" +
            "本地/局域网网关（127.0.0.1、localhost、192.168.x.x 等）不用开开关、自动放行；" +
            "公网地址只有 http 时，到 设置 → 解析服务 打开「允许明文 http」。"
}
