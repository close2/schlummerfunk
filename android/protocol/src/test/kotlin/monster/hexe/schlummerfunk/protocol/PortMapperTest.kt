package monster.hexe.schlummerfunk.protocol

import com.sun.net.httpserver.HttpServer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class PortMapperTest {
    private val local = InetAddress.getByName("127.0.0.1") as Inet4Address

    private fun udp(answer: (ByteArray) -> ByteArray?): DatagramSocket {
        val s = DatagramSocket(0, local)
        thread(isDaemon = true) {
            try {
                while (true) {
                    val p = DatagramPacket(ByteArray(2048), 2048); s.receive(p)
                    answer(p.data.copyOf(p.length))?.let { s.send(DatagramPacket(it, it.size, p.socketAddress)) }
                }
            } catch (_: java.io.IOException) { }
        }
        return s
    }

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun natPmp() {
        for ((ip, usable) in listOf("08080808" to true, "0a000001" to false, "64400001" to false)) {
            val lifetimes = CopyOnWriteArrayList<Int>()
            val router = udp { q ->
                if (q[1] == 0.toByte()) hex("0080000000000001$ip")
                else hex("0081000000000001").also { lifetimes += q[10].toInt() and 0xff shl 8 or (q[11].toInt() and 0xff) } + q.copyOfRange(4, 6) + hex("9c40") + q.copyOfRange(8, 12)
            }
            val m = PortMapper(local, local, router.localPort).open(5000)
            assertEquals(ip, if (usable) InetSocketAddress("8.8.8.8", 40000) else null, m?.external)
            if (!usable) assertEquals("the useless mapping is removed", 0, lifetimes.last())
            router.close()
        }
    }

    @Test fun upnp() {
        val calls = CopyOnWriteArrayList<String>()
        val http = HttpServer.create(InetSocketAddress(local, 0), 0)
        http.createContext("/") { x ->
            val action = x.requestHeaders.getFirst("SOAPAction")?.substringAfter('#')?.trim('"') ?: "describe"
            val body = String(x.requestBody.readBytes())
            calls += action + Regex("<NewExternalPort>(\\d+)").find(body)?.groupValues?.get(1)?.let { ":$it" }.orEmpty()
            val conflict = action == "AddPortMapping" && "<NewExternalPort>5000<" in body
            val out = when (action) {
                "describe" -> "<root><service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType><controlURL>/ctl</controlURL></service></root>"
                "GetExternalIPAddress" -> "<NewExternalIPAddress>8.8.8.8</NewExternalIPAddress>"
                else -> "<ok/>"
            }.toByteArray()
            x.sendResponseHeaders(if (conflict) 500 else 200, out.size.toLong()); x.responseBody.use { it.write(out) }
        }
        http.start()
        val silent = udp { null }
        val ssdp = udp { "HTTP/1.1 200 OK\r\nLOCATION: http://127.0.0.1:${http.address.port}/d.xml\r\n\r\n".toByteArray() }
        val mapper = PortMapper(local, local, silent.localPort, InetSocketAddress(local, ssdp.localPort))
        val m = mapper.open(5000)!!
        assertNotEquals("port 5000 is taken", 5000, m.external.port)
        assertEquals("8.8.8.8", m.external.address.hostAddress)
        mapper.closeAll()
        assertEquals("DeletePortMapping:${m.external.port}", calls.last())
        http.stop(0); silent.close(); ssdp.close()
    }

    @Test fun strangersCannotRedirect() {
        val silent = udp { null }
        val ssdp = udp { "HTTP/1.1 200 OK\r\nLOCATION: http://192.0.2.1/d.xml\r\n\r\n".toByteArray() }
        assertNull(PortMapper(local, local, silent.localPort, InetSocketAddress(local, ssdp.localPort)).open(5000))
        silent.close(); ssdp.close()
    }
}
