package com.colortrace.tether

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/** Legacy unicast DNS-SD replies. Never follow a remote SRV target. */
internal object NikonDiscovery {
    private const val SUFFIX = "._ptp._tcp.local"
    private val query = ByteArray(12).apply { this[5] = 1 } +
        "\u0004_ptp\u0004_tcp\u0005local\u0000".toByteArray() + byteArrayOf(0, 12, 0, 1)

    data class Status(val apps: String, val port: Int?) {
        val canPair get() = apps == "PAIR" && (port == null || port == 15740)
        fun describe() = when {
            port != null && port != 15740 -> "Z30 公告端口 $port，当前仅支持 15740"
            canPair -> "发现 Z30 配对服务（PAIR），请点「尝试配对」"
            apps == "WT3T" -> "发现 Z30 上传服务（WT3T）。若已在机身确认配对，请点「连接已配对相机」"
            else -> "发现 Z30（$apps），请检查机身「连接到计算机」配置"
        }
    }

    fun query(peer: InetSocketAddress): Status? = DatagramSocket().use { socket ->
        socket.connect(peer)
        socket.soTimeout = 1200
        socket.send(DatagramPacket(query, query.size))
        val packet = DatagramPacket(ByteArray(9000), 9000)
        try {
            socket.receive(packet)
            parse(packet.data.copyOf(packet.length))
        } catch (_: SocketTimeoutException) { null }
    }

    // Android can change both the SoftAP interface and its prefix after restarting tethering.
    internal fun isAp(name: String) =
        Regex("(?:ap_br_ap|ap|softap|swlan|wlan|wifi|bridge|br_ap)[0-9]+").matches(name)

    internal fun previousLeaseHint(local: String, prefix: Int, previous: String): String? {
        if (prefix != 24 || !isCameraAddress(previous) || !isCameraAddress(local)) return null
        val last = previous.substringAfterLast('.').toInt()
        if (last !in 1..254) return null
        return (local.substringBeforeLast('.') + "." + last).takeUnless { it == local }
    }

    /** Only query the camera service. One previous DHCP suffix is a hint, never an identity. */
    suspend fun find(previous: String): List<String> = withContext(Dispatchers.IO) {
        val found = linkedSetOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@withContext emptyList()
            for (iface in interfaces) {
                if (!isAp(iface.name) || !iface.isUp) continue
                for (link in iface.interfaceAddresses) {
                    val local = link.address as? Inet4Address ?: continue
                    val ip = local.hostAddress ?: continue
                    val prefix = link.networkPrefixLength.toInt()
                    if (!isCameraAddress(ip) || prefix !in 1..30) continue
                    currentCoroutineContext().ensureActive()
                    try {
                        MulticastSocket(null).use { sock ->
                            sock.bind(InetSocketAddress(local, 0))
                            sock.networkInterface = iface
                            sock.timeToLive = 255
                            val group = InetSocketAddress("224.0.0.251", 5353)
                            sock.send(DatagramPacket(query, query.size, group))
                            val until = System.nanoTime() + 1_300_000_000L
                            val buf = ByteArray(9000)
                            while (true) {
                                val left = (until - System.nanoTime()) / 1_000_000
                                if (left <= 0) break
                                sock.soTimeout = left.toInt()
                                val packet = DatagramPacket(buf, buf.size)
                                try { sock.receive(packet) } catch (_: SocketTimeoutException) { break }
                                val src = packet.address as? Inet4Address ?: continue
                                val host = src.hostAddress ?: continue
                                if (packet.port != 5353 || src == local || !isCameraAddress(host) ||
                                    !PtpIpBridge.sameSubnet(local.address, src.address, prefix)) continue
                                if (parse(buf.copyOf(packet.length)) != null) found.add(host)
                            }
                        }
                    } catch (_: IOException) { /* Some hotspot drivers suppress multicast. */ }
                    currentCoroutineContext().ensureActive()
                    if (iface.name.startsWith("wlan") || iface.name.startsWith("wifi")) continue
                    val hint = previousLeaseHint(ip, prefix, previous) ?: continue
                    if (hint !in found) try {
                        if (query(InetSocketAddress(InetAddress.getByName(hint), 5353)) != null) found.add(hint)
                    } catch (_: IOException) { /* Old lease no longer present. */ }
                }
            }
        } catch (_: IOException) { /* Manual IP remains available. */ }
        catch (_: SecurityException) { /* Interface access restricted by ROM. */ }
        found.toList()
    }

    // Only keep the model, advertised application mode and port. Ignore serial, GUID and sequence.
    fun parse(bytes: ByteArray): Status? = try {
        Reader(bytes).status()
    } catch (_: IllegalArgumentException) { null }

    private class Reader(val bytes: ByteArray) {
        var pos = 0
        fun u8(): Int {
            require(pos in bytes.indices)
            return bytes[pos++].toInt() and 255
        }
        fun u16() = (u8() shl 8) or u8()
        fun name(): String {
            var resume = -1
            val parts = mutableListOf<String>()
            repeat(64) {
                val at = pos
                val length = u8()
                when {
                    length == 0 -> {
                        if (resume >= 0) pos = resume
                        return parts.joinToString(".").lowercase()
                    }
                    length >= 192 -> {
                        val target = ((length and 63) shl 8) or u8()
                        require(target in 12 until at)
                        if (resume < 0) resume = pos
                        pos = target
                    }
                    else -> {
                        require(length <= 63 && pos + length <= bytes.size)
                        parts.add(String(bytes, pos, length, Charsets.US_ASCII))
                        pos += length
                    }
                }
            }
            throw IllegalArgumentException()
        }

        fun status(): Status? {
            pos = 2
            require(u16() and 0xFA0F == 0x8000)
            val questions = u16()
            val records = u16() + u16() + u16()
            require(questions <= 16 && records in 1..128)
            repeat(questions) { name(); pos += 4 }
            var camera: String? = null
            var apps: String? = null
            var port: Int? = null
            repeat(records) {
                val owner = name()
                val type = u16()
                val internet = u16() and 0x7fff == 1
                val alive = (u16() or u16()) != 0
                val end = u16() + pos
                require(end <= bytes.size)
                if (internet && alive && owner.endsWith(SUFFIX) &&
                    Regex("z[ _-]*30([ _-].*)?").matches(owner.removeSuffix(SUFFIX))) {
                    require(camera == null || camera == owner)
                    camera = owner
                    if (type == 33) {
                        require(end - pos >= 7)
                        pos += 4
                        port = u16()
                    }
                    if (type == 16) while (pos < end) {
                        val len = u8()
                        require(pos + len <= end)
                        val field = String(bytes, pos, len, Charsets.US_ASCII)
                        if (field.startsWith("apps=", ignoreCase = true)) {
                            val value = field.substring(5)
                            require(apps == null && Regex("[A-Za-z0-9_$-]{1,16}").matches(value))
                            apps = value
                        }
                        pos += len
                    }
                }
                pos = end
            }
            return apps?.let { Status(it, port) }
        }
    }
}
