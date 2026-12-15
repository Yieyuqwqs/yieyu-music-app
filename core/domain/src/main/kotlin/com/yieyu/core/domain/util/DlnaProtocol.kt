package com.yieyu.core.domain.util

/** DLNA / UPnP AV 投屏的纯协议层（可单测）：SSDP 发现报文、设备描述 XML 解析、
 * AVTransport SOAP 报文与 DIDL-Lite 元数据拼装、SOAP 错误提取。 */
object DlnaProtocol {

    const val SSDP_ADDRESS = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val MEDIA_RENDERER_ST = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val AV_TRANSPORT_TYPE = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RENDERING_CONTROL_TYPE =
        "urn:schemas-upnp-org:service:RenderingControl:1"

    /** M-SEARCH 发现报文（MX = 渲染器随机延迟应答的上限秒数） */
    fun mSearch(mxSeconds: Int = 2): String =
        "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: ${mxSeconds.coerceIn(1, 5)}\r\n" +
            "ST: $MEDIA_RENDERER_ST\r\n" +
            "\r\n"

    data class SsdpResponse(
        val location: String?,
        val searchTarget: String?,
        val usn: String?,
    )

    /** 解析 SSDP 应答的头（大小写不敏感）；不是 HTTP 形态返回 null */
    fun parseSsdpResponse(raw: String): SsdpResponse? {
        val lines = raw.split("\r\n", "\n")
        lines.firstOrNull()?.takeIf { it.startsWith("HTTP/") } ?: return null
        val headers = lines.drop(1).mapNotNull { line ->
            line.indexOf(':').takeIf { it > 0 }?.let { colon ->
                line.substring(0, colon).trim().lowercase() to
                    line.substring(colon + 1).trim()
            }
        }.toMap()
        return SsdpResponse(
            location = headers["location"]?.takeIf { it.isNotBlank() },
            searchTarget = headers["st"],
            usn = headers["usn"],
        )
    }

    data class Renderer(
        val name: String,
        val descriptionUrl: String,
        /** AVTransport 控制端点（绝对 URL）；null = 这台设备没声明该服务，投不了 */
        val avTransportControlUrl: String?,
        /** RenderingControl 控制端点；null = 不支持远程调音量 */
        val renderingControlUrl: String? = null,
        val manufacturer: String? = null,
    )

    /** 解析设备描述 XML：friendlyName + 各 service 的 controlURL。
     * controlURL 可能是相对路径，按 URLBase（有则用）或描述 URL 本身解析。 */
    fun parseDescription(xml: String, descriptionUrl: String): Renderer {
        val base = tagText(xml, "URLBase")?.takeIf { it.isNotBlank() } ?: descriptionUrl
        var avTransport: String? = null
        var rendering: String? = null
        // 逐个 <service>…</service> 块看 serviceType 与 controlURL 配对，
        // 不能全局找第一个 controlURL——顺序不保证，会把别的服务的端点认错
        serviceBlocks(xml).forEach { block ->
            val type = tagText(block, "serviceType") ?: return@forEach
            val control = tagText(block, "controlURL")?.takeIf { it.isNotBlank() }
                ?: return@forEach
            when {
                type.contains("AVTransport") && avTransport == null ->
                    avTransport = resolveUrl(base, control)
                type.contains("RenderingControl") && rendering == null ->
                    rendering = resolveUrl(base, control)
            }
        }
        return Renderer(
            name = tagText(xml, "friendlyName")?.takeIf { it.isNotBlank() }
                ?: hostOf(descriptionUrl)
                ?: "未知渲染器",
            descriptionUrl = descriptionUrl,
            avTransportControlUrl = avTransport,
            renderingControlUrl = rendering,
            manufacturer = tagText(xml, "manufacturer")?.takeIf { it.isNotBlank() },
        )
    }

    /** 相对 URL 解析（纯字符串，不依赖 java.net.URL 的异常语义） */
    fun resolveUrl(base: String, ref: String): String {
        val cleanRef = ref.trim()
        val schemeEnd = base.indexOf("://")
        val authorityEnd = base.indexOf('/', schemeEnd + 3)
        val origin = authorityEnd.takeIf { it >= 0 }
            ?.let { base.substring(0, it) } ?: base
        val path = authorityEnd.takeIf { it >= 0 }
            ?.let { base.substring(it) } ?: "/"
        val dir = path.substringBeforeLast('/', "") + "/"
        // 候选形态序列：绝对 / 无 scheme / 协议相对 / 根相对 / 目录相对
        return listOf<() -> String?>(
            {
                cleanRef.takeIf {
                    it.startsWith("http://", true) || it.startsWith("https://", true)
                }
            },
            { cleanRef.takeIf { schemeEnd < 0 } },
            {
                (base.substring(0, schemeEnd) + ":" + cleanRef)
                    .takeIf { cleanRef.startsWith("//") }
            },
            { (origin + cleanRef).takeIf { cleanRef.startsWith("/") } },
            { origin + dir + cleanRef },
        ).firstNotNullOf { it() }
    }

    fun hostOf(url: String): String? =
        url.indexOf("://").takeIf { it >= 0 }
            ?.let { url.substring(it + 3) }
            ?.substringBefore('/')?.substringBefore(':')
            ?.takeIf { it.isNotBlank() }

    // ---- SOAP ----

    fun soapActionHeader(serviceType: String, action: String): String =
        "\"$serviceType#$action\""

    fun setAvTransportUriBody(url: String, metadata: String): String = soapEnvelope(
        serviceType = AV_TRANSPORT_TYPE,
        action = "SetAVTransportURI",
        args = listOf(
            "InstanceID" to "0",
            "CurrentURI" to url,
            "CurrentURIMetaData" to metadata,
        ),
    )

    fun playBody(): String = soapEnvelope(
        AV_TRANSPORT_TYPE,
        "Play",
        listOf("InstanceID" to "0", "Speed" to "1"),
    )

    fun pauseBody(): String = soapEnvelope(
        AV_TRANSPORT_TYPE,
        "Pause",
        listOf("InstanceID" to "0"),
    )

    fun stopBody(): String = soapEnvelope(
        AV_TRANSPORT_TYPE,
        "Stop",
        listOf("InstanceID" to "0"),
    )

    fun setVolumeBody(volumePercent: Int): String = soapEnvelope(
        RENDERING_CONTROL_TYPE,
        "SetVolume",
        listOf(
            "InstanceID" to "0",
            "Channel" to "Master",
            "DesiredVolume" to volumePercent.coerceIn(0, 100).toString(),
        ),
    )

    private fun soapEnvelope(
        serviceType: String,
        action: String,
        args: List<Pair<String, String>>,
    ): String {
        val inner = args.joinToString("") { (name, value) ->
            "<$name>${escapeXml(value)}</$name>"
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"$serviceType\">$inner</u:$action></s:Body>" +
            "</s:Envelope>"
    }

    /** DIDL-Lite 元数据：渲染器靠它显示歌名/歌手，并按 protocolInfo 判断格式能不能播。 */
    fun didlMetadata(
        title: String,
        artist: String,
        album: String?,
        url: String,
        durationMs: Long = 0L,
        coverUrl: String? = null,
    ): String {
        val mime = mimeForUrl(url)
        val duration = durationMs.takeIf { it > 0L }
            ?.let { " duration=\"${formatDuration(it)}\"" }.orEmpty()
        val albumTag = album?.takeIf { it.isNotBlank() }?.let {
            "<upnp:album>${escapeXml(it)}</upnp:album>"
        }.orEmpty()
        val coverTag = coverUrl?.takeIf { it.startsWith("http") }?.let {
            "<upnp:albumArtURI>${escapeXml(it)}</upnp:albumArtURI>"
        }.orEmpty()
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${escapeXml(title)}</dc:title>" +
            "<dc:creator>${escapeXml(artist)}</dc:creator>" +
            "<upnp:artist>${escapeXml(artist)}</upnp:artist>" +
            albumTag + coverTag +
            "<upnp:class>object.item.audioItem.musicTrack</upnp:class>" +
            "<res protocolInfo=\"http-get:*:$mime:*\"$duration>" +
            escapeXml(url) +
            "</res></item></DIDL-Lite>"
    }

    /** 按扩展名猜 MIME；猜不出给 audio/mpeg（多数渲染器仍会试着播） */
    fun mimeForUrl(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return MIME_BY_EXTENSION
            .firstOrNull { (extensions, _) -> extensions.any { path.endsWith(it) } }
            ?.second ?: "audio/mpeg"
    }

    fun formatDuration(durationMs: Long): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return "%d:%02d:%02d".format(h, m, s)
    }

    /** 从 SOAP Fault 里提取人能看懂的错误（UPnP errorCode + 描述，
     * 没有就 faultstring）。提取不到返回 null，调用方用 HTTP 状态兜底。 */
    fun parseSoapFault(xml: String): String? =
        xml.takeIf { it.contains("Fault", ignoreCase = true) }?.let {
            listOfNotNull(
                tagText(it, "errorCode")?.let { code -> "错误码 $code" },
                tagText(it, "errorDescription"),
            ).takeIf { parts -> parts.isNotEmpty() }
                ?.joinToString(" · ")
                ?: tagText(it, "faultstring")
        }

    private val xmlEscapes = mapOf(
        '&' to "&amp;", '<' to "&lt;", '>' to "&gt;",
        '"' to "&quot;", '\'' to "&apos;",
    )

    private val MIME_BY_EXTENSION: List<Pair<List<String>, String>> = listOf(
        listOf(".flac") to "audio/flac",
        listOf(".mp3") to "audio/mpeg",
        listOf(".m4a", ".aac") to "audio/mp4",
        listOf(".ogg", ".opus") to "audio/ogg",
        listOf(".wav") to "audio/wav",
        listOf(".wma") to "audio/x-ms-wma",
    )

    fun escapeXml(raw: String): String = buildString(raw.length) {
        raw.forEach { ch -> append(xmlEscapes[ch] ?: ch.toString()) }
    }

    fun unescapeXml(raw: String): String = raw
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        // &amp; 必须最后还原，否则 &amp;lt; 会被二次还原成 <
        .replace("&amp;", "&")
        .trim()

    /** 取第一个 <tag>文本</tag>（容忍命名空间前缀与属性，大小写不敏感） */
    private fun tagText(xml: String, tag: String): String? {
        val value = tagContent(xml, tag) ?: return null
        return unescapeXml(value).takeIf { it.isNotBlank() }
    }

    /**
     * 逐个 <service…>…</service> 块的内文：开标签名后须是词边界
     * （<services> 不算），属性段止于第一个 >，内文止于第一个闭标签。
     */
    private fun serviceBlocks(xml: String): List<String> =
        TextScan.collect(xml) { index ->
            val afterName = index + "<service".length
            val tagEnd = xml.indexOf('>', afterName)
            val close = TextScan.indexOfIgnoreCase(
                xml, "</service>", maxOf(tagEnd + 1, 0),
            )
            val valid = TextScan.startsWithIgnoreCase(xml, index, "<service") &&
                TextScan.isBoundary(xml, afterName) && tagEnd >= 0 && close >= 0
            val contentStart = (tagEnd + 1).coerceIn(0, xml.length)
            (close + "</service>".length to
                xml.substring(contentStart, close.coerceIn(contentStart, xml.length)))
                .takeIf { valid }
        }.map { it.second }

    /**
     * 第一个 <[前缀:]tag …>内文</[前缀:]tag> 的内文：前缀为字母数字下划线
     * 连字符段加冒号，开标签名后须是词边界，内文止于第一个对应闭标签
     * （闭标签不带属性、> 紧跟标签名）。大小写不敏感。
     */
    private fun tagContent(xml: String, tag: String): String? =
        TextScan.occurrences(xml, "<")
            .firstNotNullOfOrNull { tagContentAt(xml, it, tag) }

    private fun tagContentAt(xml: String, open: Int, tag: String): String? {
        val nameStart = prefixedNameStart(xml, open + 1, tag)
            ?.takeIf { TextScan.isBoundary(xml, it + tag.length) }
            ?: return null
        val tagEnd = xml.indexOf('>', nameStart + tag.length)
            .takeIf { it >= 0 } ?: return null
        return TextScan.occurrences(xml, "</")
            .filter { it > tagEnd }
            .firstOrNull { close ->
                val closeNameStart = prefixedNameStart(xml, close + 2, tag)
                closeNameStart != null &&
                    xml.startsWith(">", closeNameStart + tag.length)
            }
            ?.let { xml.substring(tagEnd + 1, it) }
    }

    /**
     * [start] 处是 [tag] 本身或 前缀:tag 时返回 tag 起始下标，否则 null。
     * 前缀段贪婪但不含冒号：a:b:tag 这类双冒号形态不认（与原口径一致）。
     */
    private fun prefixedNameStart(xml: String, start: Int, tag: String): Int? {
        // 带前缀先试（services:service 里标签名是冒号后那段），不成立再试裸名
        val prefixEnd = TextScan.runEnd(xml, start) {
            TextScan.isAlnum(it) || it == '_' || it == '-'
        }
        val tagStart = prefixEnd + 1
        val prefixed = prefixEnd > start && prefixEnd < xml.length &&
            xml[prefixEnd] == ':' &&
            TextScan.startsWithIgnoreCase(xml, tagStart, tag)
        return when {
            prefixed -> tagStart
            TextScan.startsWithIgnoreCase(xml, start, tag) -> start
            else -> null
        }
    }

    // ---- 远程状态查询（队列连续投屏的轮询判定靠它） ----

    fun getTransportInfoBody(): String = soapEnvelope(
        AV_TRANSPORT_TYPE,
        "GetTransportInfo",
        listOf("InstanceID" to "0"),
    )

    fun getPositionInfoBody(): String = soapEnvelope(
        AV_TRANSPORT_TYPE,
        "GetPositionInfo",
        listOf("InstanceID" to "0"),
    )

    /** 渲染器传输状态；UNKNOWN = 回包里没有可识别的状态，如实不猜 */
    enum class TransportState {
        PLAYING,
        PAUSED,
        STOPPED,
        TRANSITIONING,
        NO_MEDIA,
        UNKNOWN,
    }

    data class TransportInfo(
        val state: TransportState,
        val rawState: String?,
        val status: String?,
    )

    /** 解析 GetTransportInfo 回包（CurrentTransportState/CurrentTransportStatus） */
    fun parseTransportInfo(xml: String): TransportInfo {
        val raw = tagText(xml, "CurrentTransportState")
        val state = when (raw?.trim()?.uppercase()) {
            "PLAYING" -> TransportState.PLAYING
            "PAUSED_PLAYBACK", "PAUSED_RECORDING" -> TransportState.PAUSED
            "STOPPED" -> TransportState.STOPPED
            "TRANSITIONING" -> TransportState.TRANSITIONING
            "NO_MEDIA_PRESENT" -> TransportState.NO_MEDIA
            else -> TransportState.UNKNOWN
        }
        return TransportInfo(
            state = state,
            rawState = raw,
            status = tagText(xml, "CurrentTransportStatus"),
        )
    }

    data class PositionInfo(
        /** 远程进度 ms；-1 = 渲染器没给/给的是 NOT_IMPLEMENTED */
        val positionMs: Long,
        /** 远程时长 ms；-1 = 没给（流式/未知时长常见） */
        val durationMs: Long,
        val trackUri: String?,
    )

    /** 解析 GetPositionInfo 回包（RelTime/TrackDuration/TrackURI） */
    fun parsePositionInfo(xml: String): PositionInfo = PositionInfo(
        positionMs = parseUpnpTime(tagText(xml, "RelTime")),
        durationMs = parseUpnpTime(tagText(xml, "TrackDuration")),
        trackUri = tagText(xml, "TrackURI"),
    )

    /** UPnP 时间 `H:MM:SS`（可带小数秒）→ ms。`NOT_IMPLEMENTED`/空/格式不对返回 -1（未知），
     * 绝不编 0 冒充进度。 */
    fun parseUpnpTime(raw: String?): Long {
        val parts = raw?.trim().orEmpty()
            .takeIf { it.isNotEmpty() && !it.equals("NOT_IMPLEMENTED", ignoreCase = true) }
            ?.split(":")?.takeIf { it.size == 3 } ?: return -1L
        val values = listOf(
            parts[0].toLongOrNull(),
            parts[1].toLongOrNull(),
            parts[2].substringBefore('.').toLongOrNull(),
        )
        val (hours, minutes, seconds) = values
            .takeIf { it.all { value -> value != null } }
            ?.map { it!! } ?: return -1L
        return listOf(hours, minutes, seconds)
            .takeIf { hours >= 0L && minutes in 0L..59L && seconds in 0L..59L }
            ?.let { ((hours * 60L + minutes) * 60L + seconds) * 1_000L }
            ?: -1L
    }
}
