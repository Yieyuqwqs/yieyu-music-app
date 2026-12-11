package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaProtocolTest {

    @Test
    fun mSearch_containsRendererTarget() {
        val packet = DlnaProtocol.mSearch()
        assertTrue(packet.startsWith("M-SEARCH * HTTP/1.1\r\n"))
        assertTrue(packet.contains("ST: urn:schemas-upnp-org:device:MediaRenderer:1"))
        assertTrue(packet.endsWith("\r\n\r\n"))
    }

    @Test
    fun parseSsdpResponse_headersCaseInsensitive() {
        val raw = "HTTP/1.1 200 OK\r\n" +
            "LOCATION: http://192.168.1.8:49152/description.xml\r\n" +
            "st: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
            "USN: uuid:abc::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"
        val parsed = DlnaProtocol.parseSsdpResponse(raw)!!
        assertEquals("http://192.168.1.8:49152/description.xml", parsed.location)
        assertEquals(DlnaProtocol.MEDIA_RENDERER_ST, parsed.searchTarget)
        assertNull(DlnaProtocol.parseSsdpResponse("not http"))
    }

    @Test
    fun parseDescription_pairsServiceTypeWithItsControlUrl() {
        val xml = """
            <root><device>
              <friendlyName>客厅电视 &amp; 音箱</friendlyName>
              <manufacturer>Acme</manufacturer>
              <serviceList>
                <service>
                  <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                  <controlURL>/upnp/render</controlURL>
                </service>
                <service>
                  <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                  <controlURL>upnp/avt</controlURL>
                </service>
              </serviceList>
            </device></root>
        """.trimIndent()
        val renderer = DlnaProtocol.parseDescription(
            xml,
            "http://192.168.1.8:49152/desc/device.xml",
        )
        assertEquals("客厅电视 & 音箱", renderer.name)
        // 相对路径按描述所在目录解析，绝对路径按 origin 解析，两者不串
        assertEquals(
            "http://192.168.1.8:49152/desc/upnp/avt",
            renderer.avTransportControlUrl,
        )
        assertEquals(
            "http://192.168.1.8:49152/upnp/render",
            renderer.renderingControlUrl,
        )
    }

    @Test
    fun parseDescription_urlBaseWinsAndMissingAvTransportIsNull() {
        val xml = """
            <root><URLBase>http://10.0.0.2:9000/base/</URLBase><device>
              <serviceList><service>
                <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                <controlURL>cm</controlURL>
              </service></serviceList>
            </device></root>
        """.trimIndent()
        val renderer = DlnaProtocol.parseDescription(xml, "http://10.0.0.2:9000/d.xml")
        assertNull(renderer.avTransportControlUrl)
        assertEquals("10.0.0.2", renderer.name)
    }

    @Test
    fun soapBodies_escapeAndCarryAction() {
        val body = DlnaProtocol.setAvTransportUriBody(
            "http://x/a.mp3?t=1&s=2",
            "<DIDL-Lite/>",
        )
        assertTrue(body.contains("<u:SetAVTransportURI"))
        assertTrue(body.contains("http://x/a.mp3?t=1&amp;s=2"))
        assertTrue(body.contains("&lt;DIDL-Lite/&gt;"))
        assertTrue(DlnaProtocol.playBody().contains("<Speed>1</Speed>"))
        assertTrue(DlnaProtocol.setVolumeBody(150).contains("<DesiredVolume>100</DesiredVolume>"))
    }

    @Test
    fun didlMetadata_mimeAndDuration() {
        val didl = DlnaProtocol.didlMetadata(
            title = "歌<名>",
            artist = "歌手",
            album = "专辑",
            url = "https://cdn.example.com/song.flac?token=abc",
            durationMs = 245_000L,
        )
        assertTrue(didl.contains("protocolInfo=\"http-get:*:audio/flac:*\""))
        assertTrue(didl.contains("duration=\"0:04:05\""))
        assertTrue(didl.contains("<dc:title>歌&lt;名&gt;</dc:title>"))
        assertEquals("audio/mpeg", DlnaProtocol.mimeForUrl("http://x/stream?id=1"))
        assertEquals("audio/mp4", DlnaProtocol.mimeForUrl("http://x/a.m4a"))
    }

    @Test
    fun parseSoapFault_extractsUpnpError() {
        val fault = """
            <s:Envelope><s:Body><s:Fault>
              <faultstring>UPnPError</faultstring>
              <detail><UPnPError>
                <errorCode>716</errorCode>
                <errorDescription>Resource not found</errorDescription>
              </UPnPError></detail>
            </s:Fault></s:Body></s:Envelope>
        """.trimIndent()
        assertEquals(
            "错误码 716 · Resource not found",
            DlnaProtocol.parseSoapFault(fault),
        )
        assertNull(DlnaProtocol.parseSoapFault("<ok/>"))
    }

    @Test
    fun resolveUrl_variants() {
        assertEquals(
            "http://h:1/a/b",
            DlnaProtocol.resolveUrl("http://h:1/x/y.xml", "/a/b"),
        )
        assertEquals(
            "http://h:1/x/b",
            DlnaProtocol.resolveUrl("http://h:1/x/y.xml", "b"),
        )
        assertEquals(
            "https://other/b",
            DlnaProtocol.resolveUrl("http://h:1/x", "https://other/b"),
        )
    }

    @Test
    fun transportAndPositionInfo_parse() {
        val transport = DlnaProtocol.parseTransportInfo(
            "<u:GetTransportInfoResponse>" +
                "<CurrentTransportState>PAUSED_PLAYBACK</CurrentTransportState>" +
                "<CurrentTransportStatus>OK</CurrentTransportStatus>" +
                "</u:GetTransportInfoResponse>",
        )
        assertEquals(DlnaProtocol.TransportState.PAUSED, transport.state)
        assertEquals("OK", transport.status)
        assertEquals(
            DlnaProtocol.TransportState.UNKNOWN,
            DlnaProtocol.parseTransportInfo("<x/>").state,
        )

        val position = DlnaProtocol.parsePositionInfo(
            "<u:GetPositionInfoResponse>" +
                "<TrackDuration>0:03:30</TrackDuration>" +
                "<TrackURI>http://cdn.example/a.mp3?x=1&amp;y=2</TrackURI>" +
                "<RelTime>0:01:05</RelTime>" +
                "</u:GetPositionInfoResponse>",
        )
        assertEquals(65_000L, position.positionMs)
        assertEquals(210_000L, position.durationMs)
        assertEquals("http://cdn.example/a.mp3?x=1&y=2", position.trackUri)

        // NOT_IMPLEMENTED/坏格式如实未知（-1），不编 0
        assertEquals(-1L, DlnaProtocol.parseUpnpTime("NOT_IMPLEMENTED"))
        assertEquals(-1L, DlnaProtocol.parseUpnpTime(null))
        assertEquals(-1L, DlnaProtocol.parseUpnpTime("12:99"))
        assertEquals(3_723_000L, DlnaProtocol.parseUpnpTime("1:02:03.5"))
        assertTrue(DlnaProtocol.getTransportInfoBody().contains("GetTransportInfo"))
        assertTrue(DlnaProtocol.getPositionInfoBody().contains("GetPositionInfo"))
    }
}
