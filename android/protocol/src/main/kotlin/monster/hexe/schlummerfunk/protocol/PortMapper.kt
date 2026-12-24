package monster.hexe.schlummerfunk.protocol

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL

/**
 * Opens UDP ports on the home router, by NAT-PMP or UPnP. Only used if the user has switched it on.
 * All methods block; call them from a background thread.
 */
class PortMapper(
    private val own: Inet4Address,
    private val gateway: Inet4Address,
    private val natPmpPort: Int = 5351,
    private val ssdp: InetSocketAddress = InetSocketAddress("239.255.255.250", 1900),
) {
    data class Mapping(val internalPort: Int, val external: InetSocketAddress)
    private class Upnp(val control: URL, val service: String)

    private val mapped = HashMap<Int, Mapping>()
    private var usesPmp = false
    private var upnp: Upnp? = null

    /** Null if the router does not support it or has no public address itself. */
    @Synchronized
    fun open(port: Int): Mapping? {
        val result = try { pmp(port) } catch (_: IOException) { null }?.also { usesPmp = true }
            ?: try { upnp(port) } catch (_: IOException) { null }
            ?: return null
        mapped[port] = result
        return result.takeIf { isPublic(it.external.address) } ?: run { close(port); null }
    }

    /** Leases end after an hour; call this every half hour. */
    @Synchronized
    fun renew() = mapped.keys.toList().forEach { port -> open(port) }

    @Synchronized
    fun close(port: Int) {
        val mapping = mapped.remove(port) ?: return
        try {
            if (usesPmp) request(byteArrayOf(0, 1, 0, 0) + short(port) + short(0) + int(0), 16)
            else upnp?.let { soap(it, "DeletePortMapping",
                "NewRemoteHost" to "", "NewExternalPort" to "${mapping.external.port}", "NewProtocol" to "UDP") }
        } catch (_: IOException) { }
    }

    @Synchronized
    fun closeAll() = mapped.keys.toList().forEach(::close)

    private fun short(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun int(v: Int) = short(v ushr 16) + short(v)

    private fun request(data: ByteArray, size: Int): ByteArray? = DatagramSocket(InetSocketAddress(own, 0)).use { s ->
        s.connect(InetSocketAddress(gateway, natPmpPort))
        for (wait in listOf(250, 500)) {
            s.send(DatagramPacket(data, data.size))
            s.soTimeout = wait
            val p = DatagramPacket(ByteArray(64), 64)
            try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
            val ok = p.length >= size && p.data[1] == (data[1] + 128).toByte() && p.data[2] == 0.toByte() && p.data[3] == 0.toByte()
            return if (ok) p.data else null
        }
        null
    }

    private fun pmp(port: Int): Mapping? {
        val address = request(byteArrayOf(0, 0), 12) ?: return null
        val map = request(byteArrayOf(0, 1, 0, 0) + short(port) + short(port) + int(LEASE), 16) ?: return null
        val external = ((map[10].toInt() and 0xff) shl 8) or (map[11].toInt() and 0xff)
        return Mapping(port, InetSocketAddress(InetAddress.getByAddress(address.copyOfRange(8, 12)), external))
    }

    private fun upnp(port: Int): Mapping? {
        val device = upnp ?: discover()?.also { upnp = it } ?: return null
        val ip = tag(soap(device, "GetExternalIPAddress") ?: return null, "NewExternalIPAddress") ?: return null
        val external = parseHostPort("$ip:1")?.address ?: return null
        val candidates = listOf(port) + mapped[port]?.external?.port.let(::listOfNotNull) + List(2) { (20_000..60_000).random() }
        for (p in candidates) {
            soap(device, "AddPortMapping", "NewRemoteHost" to "", "NewExternalPort" to "$p", "NewProtocol" to "UDP",
                "NewInternalPort" to "$port", "NewInternalClient" to own.hostAddress!!, "NewEnabled" to "1",
                "NewPortMappingDescription" to "sf", "NewLeaseDuration" to "$LEASE") ?: continue
            return Mapping(port, InetSocketAddress(external, p))
        }
        return null
    }

    private fun discover(): Upnp? = DatagramSocket(InetSocketAddress(own, 0)).use { s ->
        val target = "urn:schemas-upnp-org:device:InternetGatewayDevice:1"
        val query = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: $target\r\n\r\n".toByteArray()
        repeat(2) { s.send(DatagramPacket(query, query.size, ssdp)) }
        val end = System.nanoTime() + 2_500_000_000
        while (true) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return null
            s.soTimeout = left.toInt() + 1
            val p = DatagramPacket(ByteArray(2048), 2048)
            try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { return null }
            if (p.address != gateway) continue // others in the network must not redirect us
            val location = String(p.data, 0, p.length).lineSequence()
                .firstOrNull { it.startsWith("location:", true) }?.substringAfter(':')?.trim() ?: continue
            describe(location)?.let { return it }
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    private fun ownUrl(url: URL) = url.protocol == "http" && url.host == gateway.hostAddress

    private fun describe(location: String): Upnp? {
        val url = try { URL(location) } catch (_: IOException) { return null }
        if (!ownUrl(url)) return null
        val xml = http(url, null, null) ?: return null
        for (block in Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            val type = tag(block.value, "serviceType") ?: continue
            if (!type.contains(":WANIPConnection:") && !type.contains(":WANPPPConnection:")) continue
            val control = URL(url, tag(block.value, "controlURL") ?: continue)
            if (ownUrl(control)) return Upnp(control, type)
        }
        return null
    }

    private fun soap(device: Upnp, action: String, vararg args: Pair<String, String>): String? {
        val body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"${device.service}\">" +
            args.joinToString("") { (k, v) -> "<$k>$v</$k>" } + "</u:$action></s:Body></s:Envelope>"
        return http(device.control, "\"${device.service}#$action\"", body)
    }

    private fun http(url: URL, action: String?, body: String?): String? {
        val c = url.openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
        c.connectTimeout = 2000
        c.readTimeout = 3000
        c.instanceFollowRedirects = false
        return try {
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                c.setRequestProperty("SOAPAction", action)
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            if (c.responseCode != 200) null
            else c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (out.size() < 256 * 1024) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
                out.toString("UTF-8")
            }
        } finally {
            c.disconnect()
        }
    }

    private fun tag(xml: String, name: String) =
        Regex("<$name[^>]*>\\s*([^<]*?)\\s*</$name>").find(xml)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }

    companion object {
        const val LEASE = 3600

        fun isPublic(a: InetAddress): Boolean {
            if (a !is Inet4Address || a.isSiteLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress) return false
            val b = a.address
            return !(b[0].toInt() == 100 && (b[1].toInt() and 0xc0) == 64) // carrier NAT
        }
    }
}
