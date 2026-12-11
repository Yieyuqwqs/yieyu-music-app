package com.yieyu.music

import android.content.Context
import android.net.wifi.WifiManager
import com.yieyu.core.domain.util.DlnaProtocol
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * DLNA 投屏的网络层：SSDP 组播发现 + 设备描述拉取 + AVTransport SOAP。
 * 协议拼装/解析全在 [DlnaProtocol]（纯逻辑可单测），这里只做收发，
 * 且所有失败都以异常带人话原因抛回 UI 显示，不吞、不假装成功。
 *
 * 发现需要 WiFi 组播锁：不少机型默认过滤组播包，不拿锁就收不到应答，
 * 表现为「搜不到任何设备」。锁只在发现期间持有，用完即放。
 */
class DlnaClient(context: Context) {

    private val appContext = context.applicationContext

    /**
     * 发现局域网里的 MediaRenderer。发 2 次 M-SEARCH（UDP 无确认，
     * 丢一包很常见），收集应答直到超时，按描述 URL 去重后逐台拉描述。
     * 拉描述失败的设备跳过但计数，UI 如实提示「另有 N 台没响应」。
     */
    suspend fun discover(timeoutMs: Long = 3_500L): DiscoverResult =
        withContext(Dispatchers.IO) {
            val locations = linkedSetOf<String>()
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val multicastLock = wifi?.createMulticastLock("yieyu-dlna")?.apply {
                setReferenceCounted(false)
                runCatching { acquire() }
            }
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = 400
                    val address = InetAddress.getByName(DlnaProtocol.SSDP_ADDRESS)
                    val payload = DlnaProtocol.mSearch().toByteArray(Charsets.UTF_8)
                    val packet = DatagramPacket(
                        payload,
                        payload.size,
                        address,
                        DlnaProtocol.SSDP_PORT,
                    )
                    socket.send(packet)
                    val deadline = System.currentTimeMillis() + timeoutMs
                    var resent = false
                    val buffer = ByteArray(4096)
                    while (System.currentTimeMillis() < deadline) {
                        if (!resent &&
                            System.currentTimeMillis() > deadline - timeoutMs / 2
                        ) {
                            resent = true
                            runCatching { socket.send(packet) }
                        }
                        val response = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(response)
                        } catch (e: SocketTimeoutException) {
                            continue
                        }
                        val text = String(
                            response.data,
                            0,
                            response.length,
                            Charsets.UTF_8,
                        )
                        DlnaProtocol.parseSsdpResponse(text)?.location?.let {
                            locations += it
                        }
                    }
                }
            } finally {
                runCatching { multicastLock?.release() }
            }

            val renderers = mutableListOf<DlnaProtocol.Renderer>()
            var failed = 0
            locations.forEach { location ->
                runCatching {
                    val xml = httpGet(location)
                    DlnaProtocol.parseDescription(xml, location)
                }.onSuccess { renderers += it }
                    .onFailure { failed++ }
            }
            DiscoverResult(
                renderers = renderers.sortedBy { it.name },
                unresponsiveCount = failed,
            )
        }

    data class DiscoverResult(
        val renderers: List<DlnaProtocol.Renderer>,
        val unresponsiveCount: Int,
    )

    /** 把直链推给渲染器并开始播放；任一步失败抛带原因的异常 */
    suspend fun cast(
        renderer: DlnaProtocol.Renderer,
        url: String,
        title: String,
        artist: String,
        album: String?,
        durationMs: Long,
        coverUrl: String?,
    ) = withContext(Dispatchers.IO) {
        val control = renderer.avTransportControlUrl
            ?: throw IOException("「${renderer.name}」没有声明 AVTransport 服务，无法投屏")
        val metadata = DlnaProtocol.didlMetadata(
            title = title,
            artist = artist,
            album = album,
            url = url,
            durationMs = durationMs,
            coverUrl = coverUrl,
        )
        soap(
            control,
            DlnaProtocol.AV_TRANSPORT_TYPE,
            "SetAVTransportURI",
            DlnaProtocol.setAvTransportUriBody(url, metadata),
        )
        soap(
            control,
            DlnaProtocol.AV_TRANSPORT_TYPE,
            "Play",
            DlnaProtocol.playBody(),
        )
        Unit
    }

    /** 恢复远程播放（暂停后继续，不重投直链） */
    suspend fun play(renderer: DlnaProtocol.Renderer) = withContext(Dispatchers.IO) {
        soap(
            avTransport(renderer),
            DlnaProtocol.AV_TRANSPORT_TYPE,
            "Play",
            DlnaProtocol.playBody(),
        )
        Unit
    }

    suspend fun pause(renderer: DlnaProtocol.Renderer) = withContext(Dispatchers.IO) {
        soap(
            avTransport(renderer),
            DlnaProtocol.AV_TRANSPORT_TYPE,
            "Pause",
            DlnaProtocol.pauseBody(),
        )
        Unit
    }

    suspend fun stop(renderer: DlnaProtocol.Renderer) = withContext(Dispatchers.IO) {
        soap(
            avTransport(renderer),
            DlnaProtocol.AV_TRANSPORT_TYPE,
            "Stop",
            DlnaProtocol.stopBody(),
        )
        Unit
    }

    suspend fun setVolume(renderer: DlnaProtocol.Renderer, percent: Int) =
        withContext(Dispatchers.IO) {
            val control = renderer.renderingControlUrl
                ?: throw IOException("「${renderer.name}」不支持远程调音量")
            soap(
                control,
                DlnaProtocol.RENDERING_CONTROL_TYPE,
                "SetVolume",
                DlnaProtocol.setVolumeBody(percent),
            )
            Unit
        }

    /** 远程传输状态（队列续播轮询判定用） */
    suspend fun transportInfo(
        renderer: DlnaProtocol.Renderer,
    ): DlnaProtocol.TransportInfo = withContext(Dispatchers.IO) {
        DlnaProtocol.parseTransportInfo(
            soap(
                avTransport(renderer),
                DlnaProtocol.AV_TRANSPORT_TYPE,
                "GetTransportInfo",
                DlnaProtocol.getTransportInfoBody(),
            ),
        )
    }

    /** 远程进度/时长（续播判定 + 停投回本机对齐用） */
    suspend fun positionInfo(
        renderer: DlnaProtocol.Renderer,
    ): DlnaProtocol.PositionInfo = withContext(Dispatchers.IO) {
        DlnaProtocol.parsePositionInfo(
            soap(
                avTransport(renderer),
                DlnaProtocol.AV_TRANSPORT_TYPE,
                "GetPositionInfo",
                DlnaProtocol.getPositionInfoBody(),
            ),
        )
    }

    private fun avTransport(renderer: DlnaProtocol.Renderer): String =
        renderer.avTransportControlUrl
            ?: throw IOException("「${renderer.name}」没有声明 AVTransport 服务")

    private fun httpGet(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 3_000
            setRequestProperty("User-Agent", "YieYuMusic DLNA")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("设备描述拉取失败（HTTP $code）")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            connection.disconnect()
        }
    }

    /** 发一条 SOAP 并返回回包文本（查询类动作要解析回包） */
    private fun soap(
        controlUrl: String,
        serviceType: String,
        action: String,
        body: String,
    ): String {
        val connection = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4_000
            readTimeout = 6_000
            doOutput = true
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty(
                "SOAPAction",
                DlnaProtocol.soapActionHeader(serviceType, action),
            )
            setRequestProperty("User-Agent", "YieYuMusic DLNA")
        }
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val responseText = runCatching {
                val stream = if (code in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }
                stream?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            }.getOrDefault("")
            if (code !in 200..299) {
                val fault = DlnaProtocol.parseSoapFault(responseText)
                throw IOException(
                    "渲染器拒绝了 $action（HTTP $code）" +
                        (fault?.let { "：$it" } ?: ""),
                )
            }
            // 个别渲染器 HTTP 200 里塞 SOAP Fault，也要如实报
            DlnaProtocol.parseSoapFault(responseText)?.let { fault ->
                throw IOException("渲染器拒绝了 $action：$fault")
            }
            return responseText
        } finally {
            connection.disconnect()
        }
    }
}
