package com.minimal.tvlauncher

import android.content.Context
import android.net.wifi.WifiManager
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID

// 内置无广告 DLNA / UPnP MediaRenderer 投屏接收端（不依赖电视厂商组件）
class DlnaReceiver(
    private val context: Context,
    private val friendlyName: String = "极简客厅电视",
    private val listener: Listener
) {
    interface Listener {
        fun onCastPlayUrl(url: String)
        fun onCastResume()
        fun onCastPause()
        fun onCastStop()
        fun onCastSeek(positionMs: Long)
        fun getCastTransportState(): String
        fun getCastPositionMs(): Long
        fun getCastDurationMs(): Long
    }

    @Volatile
    private var running = false
    private var multicastLock: WifiManager.MulticastLock? = null
    private var serverSocket: ServerSocket? = null
    private var ssdpSocket: MulticastSocket? = null
    private val deviceUuid = "uuid:" + UUID.nameUUIDFromBytes("minimal-tv-dlna-v3".toByteArray())
    var localIp: String = "0.0.0.0"
        private set
    var httpPort: Int = 8200
        private set

    fun start() {
        if (running) return
        running = true
        localIp = resolveLocalIpv4()

        // 申请 Wi-Fi 多播锁以接收手机发来的 SSDP 搜索包
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("MinimalTvDlna")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }

        // 启动 HTTP SOAP 控制服务端（优先绑定 8200 端口）
        Thread({ runHttpServer() }, "DlnaHttpThread").apply {
            isDaemon = true
            start()
        }

        // 启动 SSDP 局域网广播发现监听
        Thread({ runSsdpDiscovery() }, "DlnaSsdpThread").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        runCatching { ssdpSocket?.close() }
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
    }

    private fun runHttpServer() {
        for (port in 8200..8210) {
            try {
                serverSocket = ServerSocket(port)
                httpPort = port
                break
            } catch (_: Exception) {
            }
        }
        val srv = serverSocket ?: return
        while (running) {
            try {
                val client = srv.accept()
                Thread({ handleHttpClient(client) }, "DlnaClient").apply {
                    isDaemon = true
                    start()
                }
            } catch (_: Exception) {
                if (!running) break
            }
        }
    }

    private fun handleHttpClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 5000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()

            val headerBytes = readUntilDoubleCrlf(input) ?: return
            val headerText = String(headerBytes, Charsets.UTF_8)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return

            val requestLine = lines[0].split(" ")
            if (requestLine.size < 2) return
            val method = requestLine[0].uppercase(Locale.US)
            val path = requestLine[1]

            var contentLength = 0
            var soapAction = ""
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase(Locale.US)
                    val v = line.substring(idx + 1).trim()
                    if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                    if (k == "soapaction") soapAction = v.trim('"')
                }
            }

            val body = if (contentLength > 0 && contentLength < 256 * 1024) {
                val buf = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(buf, read, contentLength - read)
                    if (n <= 0) break
                    read += n
                }
                String(buf, 0, read, Charsets.UTF_8)
            } else ""

            when {
                method == "GET" && path.contains("description.xml") -> {
                    writeHttpXml(out, buildDescriptionXml())
                }
                method == "GET" && path.contains("AVTransport1.xml") -> {
                    writeHttpXml(out, buildAvTransportScpdXml())
                }
                method == "POST" -> {
                    val responseXml = handleSoapAction(soapAction, body)
                    writeHttpXml(out, responseXml)
                }
                else -> {
                    writeHttpXml(out, "<ok/>")
                }
            }
        }
    }

    private fun handleSoapAction(soapAction: String, body: String): String {
        val action = soapAction.substringAfterLast('#', "")
            .ifEmpty {
                when {
                    body.contains("SetAVTransportURI") -> "SetAVTransportURI"
                    body.contains("GetPositionInfo") -> "GetPositionInfo"
                    body.contains("GetTransportInfo") -> "GetTransportInfo"
                    body.contains("GetMediaInfo") -> "GetMediaInfo"
                    body.contains("Pause") -> "Pause"
                    body.contains("Stop") -> "Stop"
                    body.contains("Seek") -> "Seek"
                    else -> "Play"
                }
            }

        when (action) {
            "SetAVTransportURI" -> {
                val rawUri = extractTag(body, "CurrentURI")
                val cleanUri = rawUri
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .trim()
                if (cleanUri.startsWith("http://") || cleanUri.startsWith("https://")) {
                    listener.onCastPlayUrl(cleanUri)
                }
            }
            "Play" -> listener.onCastResume()
            "Pause" -> listener.onCastPause()
            "Stop" -> listener.onCastStop()
            "Seek" -> {
                val target = extractTag(body, "Target")
                val ms = parseHmsToMs(target)
                if (ms >= 0) listener.onCastSeek(ms)
            }
            "GetTransportInfo" -> {
                val state = listener.getCastTransportState()
                return wrapSoap(
                    "GetTransportInfoResponse",
                    "<CurrentTransportState>$state</CurrentTransportState>" +
                        "<CurrentTransportStatus>OK</CurrentTransportStatus>" +
                        "<CurrentSpeed>1</CurrentSpeed>"
                )
            }
            "GetPositionInfo" -> {
                val pos = formatMsToHms(listener.getCastPositionMs())
                val dur = formatMsToHms(listener.getCastDurationMs())
                return wrapSoap(
                    "GetPositionInfoResponse",
                    "<Track>1</Track><TrackDuration>$dur</TrackDuration>" +
                        "<TrackMetaData/><TrackURI/>" +
                        "<RelTime>$pos</RelTime><AbsTime>$pos</AbsTime>" +
                        "<RelCount>2147483647</RelCount><AbsCount>2147483647</AbsCount>"
                )
            }
            "GetMediaInfo" -> {
                val dur = formatMsToHms(listener.getCastDurationMs())
                return wrapSoap(
                    "GetMediaInfoResponse",
                    "<NrTracks>1</NrTracks><MediaDuration>$dur</MediaDuration>" +
                        "<CurrentURI/><CurrentURIMetaData/><NextURI/><NextURIMetaData/>" +
                        "<PlayMedium>NETWORK</PlayMedium><RecordMedium>NOT_IMPLEMENTED</RecordMedium>" +
                        "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>"
                )
            }
        }
        return wrapSoap("${action}Response", "")
    }

    private fun runSsdpDiscovery() {
        try {
            val group = InetAddress.getByName("239.255.255.250")
            val sock = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(1900))
                joinGroup(group)
            }
            ssdpSocket = sock
            val buf = ByteArray(2048)

            while (running) {
                val packet = DatagramPacket(buf, buf.size)
                sock.receive(packet)
                val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                if (msg.contains("M-SEARCH") &&
                    (msg.contains("MediaRenderer") || msg.contains("AVTransport") || msg.contains("ssdp:all") || msg.contains("upnp:rootdevice"))
                ) {
                    localIp = resolveLocalIpv4()
                    val resp = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("CACHE-CONTROL: max-age=1800\r\n")
                        append("EXT:\r\n")
                        append("LOCATION: http://$localIp:$httpPort/description.xml\r\n")
                        append("SERVER: Android/11 UPnP/1.0 MinimalTV/3.0\r\n")
                        append("ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n")
                        append("USN: $deviceUuid::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n")
                    }.toByteArray(Charsets.UTF_8)
                    val reply = DatagramPacket(resp, resp.size, packet.address, packet.port)
                    sock.send(reply)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun writeHttpXml(out: OutputStream, xml: String) {
        val bytes = xml.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/xml; charset=\"utf-8\"\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun readUntilDoubleCrlf(input: BufferedInputStream): ByteArray? {
        val out = ArrayList<Byte>(512)
        var state = 0
        while (out.size < 16384) {
            val b = input.read()
            if (b == -1) break
            out.add(b.toByte())
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return out.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return if (out.isEmpty()) null else out.toByteArray()
    }

    private fun extractTag(xml: String, tag: String): String {
        val regex = Regex("""<(?:[a-zA-Z0-9_]+:)?$tag[^>]*>(.*?)</(?:[a-zA-Z0-9_]+:)?$tag>""", RegexOption.DOT_MATCHES_ALL)
        return regex.find(xml)?.groupValues?.get(1)?.trim().orEmpty()
    }

    private fun wrapSoap(tag: String, inner: String): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body><u:$tag xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">$inner</u:$tag></s:Body>
</s:Envelope>"""
    }

    private fun buildDescriptionXml(): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>$friendlyName</friendlyName>
    <manufacturer>MinimalTV</manufacturer>
    <modelName>MinimalTV-3.0</modelName>
    <UDN>$deviceUuid</UDN>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <controlURL>/upnp/control/AVTransport1</controlURL>
        <eventSubURL>/upnp/event/AVTransport1</eventSubURL>
        <SCPDURL>/AVTransport1.xml</SCPDURL>
      </service>
    </serviceList>
  </device>
</root>"""
    }

    private fun buildAvTransportScpdXml(): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>SetAVTransportURI</name></action>
    <action><name>Play</name></action>
    <action><name>Pause</name></action>
    <action><name>Stop</name></action>
    <action><name>Seek</name></action>
    <action><name>GetTransportInfo</name></action>
    <action><name>GetPositionInfo</name></action>
    <action><name>GetMediaInfo</name></action>
  </actionList>
</scpd>"""
    }

    private fun resolveLocalIpv4(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "0.0.0.0"
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: continue
                    }
                }
            }
            "0.0.0.0"
        } catch (_: Exception) {
            "0.0.0.0"
        }
    }

    private fun formatMsToHms(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun parseHmsToMs(hms: String): Long {
        val parts = hms.split(":")
        if (parts.size != 3) return -1L
        val h = parts[0].toLongOrNull() ?: return -1L
        val m = parts[1].toLongOrNull() ?: return -1L
        val s = parts[2].substringBefore('.').toLongOrNull() ?: return -1L
        return ((h * 3600) + (m * 60) + s) * 1000L
    }
}
