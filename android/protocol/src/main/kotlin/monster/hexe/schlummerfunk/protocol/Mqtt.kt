package monster.hexe.schlummerfunk.protocol

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/** Address of an MQTT broker as the user enters it: "homeassistant.local", "192.0.2.7:1884" or "mqtts://example.org". */
data class Broker(val host: String, val port: Int, val tls: Boolean) {
    companion object {
        fun parse(text: String): Broker? {
            val scheme = text.substringBefore("://", "mqtt").lowercase()
            val tls = when (scheme) { "mqtt", "tcp" -> false; "mqtts", "ssl", "tls" -> true; else -> return null }
            val rest = text.substringAfter("://").trimEnd('/')
            val match = Regex("""(\[[0-9a-fA-F:.%]+]|[A-Za-z0-9._-]{1,253})(?::(\d{1,5}))?""").matchEntire(rest) ?: return null
            val port = match.groupValues[2].ifEmpty { if (tls) "8883" else "1883" }.toInt()
            return Broker(match.groupValues[1].removeSurrounding("[", "]"), port, tls).takeIf { port in 1..65535 }
        }
    }
}

/**
 * Tells an MQTT 3.1.1 broker the latest state of some topics. It only sends: it subscribes to nothing, so nobody can control the
 * phone this way. After an interruption the broker gets everything again. [aliveTopic] says "online" or, also if this phone is
 * suddenly gone, "offline".
 */
class Mqtt(
    private val broker: Broker,
    private val user: String,
    private val password: String,
    private val clientId: String,
    private val aliveTopic: String,
    private val pingMs: Long = 20_000,
    private val retryMs: Long = 5_000,
    /** Called on the thread of the connection. */
    private val onState: (State) -> Unit,
) {
    enum class State { CONNECTING, CONNECTED, REFUSED, UNREACHABLE }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private val lock = Object()
    private val topics = LinkedHashMap<String, String>()
    private val waiting = LinkedHashSet<String>()
    private var closed = false

    init {
        thread(isDaemon = true, name = "mqtt") { run() }
    }

    fun publish(topic: String, payload: String): Unit = synchronized(lock) {
        if (topics.put(topic, payload) == payload) return
        waiting += topic
        lock.notifyAll()
    }

    /** Says goodbye if there is a connection, and does not wait for it. */
    fun close(): Unit = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }

    private fun run() {
        var failures = 0
        while (true) {
            synchronized(lock) { if (closed) return }
            onState(State.CONNECTING)
            var connected = false
            val state = try {
                open().use { s ->
                    val code = connect(s)
                    if (code != 0) State.REFUSED else {
                        connected = true
                        onState(State.CONNECTED)
                        serve(s)
                        return
                    }
                }
            } catch (_: IOException) { State.UNREACHABLE } catch (_: RuntimeException) { State.UNREACHABLE }
            onState(state)
            failures = if (connected) 0 else failures + 1
            val end = System.nanoTime() + retryMs * 1_000_000 * (1L shl failures.coerceIn(0, 6))
            synchronized(lock) {
                while (!closed) {
                    val left = (end - System.nanoTime()) / 1_000_000
                    if (left <= 0) break
                    lock.wait(left)
                }
            }
        }
    }

    private fun open(): Socket {
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(broker.host, broker.port), 10_000)
            plain.soTimeout = 10_000
            if (!broker.tls) return plain
            val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, broker.host, broker.port, true) as SSLSocket
            s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" } // otherwise any certificate would do
            s.startHandshake()
            return s
        } catch (e: IOException) {
            plain.close()
            throw e
        }
    }

    /** The broker's return code, 0 is success. */
    private fun connect(s: Socket): Int {
        val body = Packet().text("MQTT").byte(4)
            .byte(0x02 or 0x04 or 0x20 or (if (user.isNotEmpty()) 0x80 else 0) or (if (user.isNotEmpty() && password.isNotEmpty()) 0x40 else 0))
            .short(KEEP_ALIVE_SECONDS).text(clientId).text(aliveTopic).text("offline")
        if (user.isNotEmpty()) body.text(user)
        if (user.isNotEmpty() && password.isNotEmpty()) body.text(password)
        s.getOutputStream().write(body.packet(0x10))
        val (type, answer) = read(s)
        if (type != 0x20 || answer.size != 2) throw IOException("no broker")
        return answer[1].toInt() and 0xff
    }

    private fun serve(s: Socket) {
        val out = s.getOutputStream()
        fun publish(topic: String, payload: String) = out.write(Packet().text(topic).raw(payload.toByteArray()).packet(0x31)) // retained
        synchronized(lock) { waiting += topics.keys }
        publish(aliveTopic, "online")
        while (true) {
            val (messages, end) = synchronized(lock) {
                if (waiting.isEmpty() && !closed) lock.wait(pingMs)
                waiting.map { it to topics.getValue(it) }.also { waiting.clear() } to closed
            }
            messages.forEach { (topic, payload) -> publish(topic, payload) }
            if (end) {
                publish(aliveTopic, "offline")
                out.write(byteArrayOf(0xE0.toByte(), 0))
                return
            }
            if (messages.isNotEmpty()) continue
            out.write(byteArrayOf(0xC0.toByte(), 0))
            if (read(s).first != 0xD0) throw IOException("no answer to a ping")
        }
    }

    private fun read(s: Socket): Pair<Int, ByteArray> {
        val input = s.getInputStream()
        fun byte() = input.read().also { if (it < 0) throw IOException("closed") }
        val type = byte() and 0xf0
        val size = byte()
        if (size > 127) throw IOException("unexpected packet") // answers to what is sent here are tiny
        return type to ByteArray(size) { byte().toByte() }
    }

    private class Packet {
        private val bytes = ByteArrayOutputStream()
        fun byte(v: Int) = apply { bytes.write(v) }
        fun short(v: Int) = byte(v shr 8).byte(v and 0xff)
        fun raw(v: ByteArray) = apply { bytes.write(v) }
        fun text(v: String) = v.toByteArray().let { short(it.size).raw(it) }
        fun packet(type: Int): ByteArray {
            val head = ByteArrayOutputStream()
            head.write(type)
            var size = bytes.size()
            do {
                val low = size % 128
                size /= 128
                head.write(if (size > 0) low or 0x80 else low)
            } while (size > 0)
            return head.toByteArray() + bytes.toByteArray()
        }
    }

    private companion object { const val KEEP_ALIVE_SECONDS = 60 }
}
