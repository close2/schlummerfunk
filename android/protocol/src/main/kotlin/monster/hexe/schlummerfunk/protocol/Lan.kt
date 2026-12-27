package monster.hexe.schlummerfunk.protocol

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val MAX_LINE = 64 * 1024
private const val READ_TIMEOUT = 90_000
private const val PING_SECONDS = 25L

/** One JSON object per line over TCP. Writing never blocks the caller. */
internal class LineSocket(private val socket: Socket) {
    private val queue = LinkedBlockingQueue<String>(200)
    private val input: InputStream = BufferedInputStream(socket.getInputStream())

    init {
        socket.tcpNoDelay = true
        socket.soTimeout = READ_TIMEOUT
        thread(isDaemon = true, name = "lan-write") {
            try {
                val out = socket.getOutputStream()
                while (!socket.isClosed) {
                    val line = queue.poll(PING_SECONDS, TimeUnit.SECONDS) ?: Frame("ping").encode()
                    out.write((line + "\n").toByteArray())
                    out.flush()
                }
            } catch (_: IOException) {
                close()
            }
        }
    }

    var timeout: Int
        get() = socket.soTimeout
        set(value) { socket.soTimeout = value }

    val isClosed: Boolean get() = socket.isClosed

    /** Lines that wait. */
    val waiting: Int get() = queue.size

    fun send(frame: Frame) {
        if (!queue.offer(frame.encode())) close()
    }

    /** Null at the end of the connection, or if the line is not complete at [deadline] (nanoTime). */
    fun read(deadline: Long? = null): Frame? {
        val line = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0 || line.size() > MAX_LINE || (deadline != null && System.nanoTime() - deadline > 0)) return null
            if (c == '\n'.code) break
            line.write(c)
        }
        return Frame.decode(line.toString("UTF-8")) ?: Frame()
    }

    fun close() {
        try { socket.close() } catch (_: IOException) { }
    }
}

/**
 * The baby phone's side of the LAN connection.
 * [accept] is called on a reader thread. It returns false for messages that do not decrypt.
 */
class LanServer(
    preferredPort: Int,
    private val knowsTopic: (String) -> Boolean,
    private val accept: (topic: String, data: String) -> Boolean,
    private val onJoined: (topic: String) -> Unit,
    /** Shorter in tests. */
    private val firstMessageMs: Int = 5_000,
) {
    private class Entry(val address: InetAddress?, @Volatile var topic: String = "", @Volatile var proven: Boolean = false, val since: Long = System.nanoTime())

    private val server = open(preferredPort)
    private val connections = ConcurrentHashMap<LineSocket, Entry>()
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true, name = "lan-accept") {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                val sameIp = connections.entries.filter { !it.value.proven && it.value.address == socket.inetAddress }
                if (sameIp.size >= MAX_UNPROVEN_PER_IP) sameIp.minByOrNull { it.value.since }?.key?.close()
                if (connections.size >= MAX_CONNECTIONS) {
                    val oldest = connections.entries.filter { !it.value.proven }.minByOrNull { it.value.since }?.key
                    if (oldest == null) {
                        socket.close()
                        continue
                    }
                    connections.remove(oldest)
                    oldest.close()
                }
                thread(isDaemon = true, name = "lan-read") { serve(socket) }
            }
        }
    }

    private fun open(port: Int): ServerSocket {
        for (p in listOf(port, 0)) {
            val s = ServerSocket()
            try {
                s.reuseAddress = true
                s.bind(InetSocketAddress(p))
                return s
            } catch (e: IOException) {
                s.close()
                if (p == 0) throw e
            }
        }
        error("unreachable")
    }

    private fun serve(socket: Socket) {
        var line: LineSocket? = null
        try {
            line = LineSocket(socket)
            val entry = Entry(socket.inetAddress)
            connections[line] = entry
            val deadline = System.nanoTime() + firstMessageMs * 1_000_000L
            var proven = false
            var topic = ""
            while (true) {
                if (!proven) {
                    val left = (deadline - System.nanoTime()) / 1_000_000
                    if (left <= 0) return
                    line.timeout = left.toInt() + 1
                }
                val frame = line.read(deadline.takeIf { !proven }) ?: return
                when (frame.t) {
                    "join" -> {
                        topic = frame.topic?.takeIf(knowsTopic) ?: return
                        entry.topic = topic
                        onJoined(topic)
                    }
                    "msg" -> {
                        if (topic.isEmpty() || !accept(topic, frame.data ?: return)) return
                        if (!proven) {
                            proven = true
                            entry.proven = true
                            line.timeout = READ_TIMEOUT
                        }
                    }
                }
            }
        } catch (_: IOException) {
        } finally {
            line?.let { connections.remove(it); it.close() } ?: socket.close()
        }
    }

    /** [late]: worthless if it arrives late, so it does not join a queue. */
    fun send(topic: String, data: String, late: Boolean = true) {
        connections.forEach { (line, e) -> if (e.topic == topic && (late || line.waiting < 5)) line.send(Frame("msg", topic = topic, data = data)) }
    }

    fun disconnect(topic: String) = connections.forEach { (line, e) -> if (e.topic == topic) line.close() }

    fun close() {
        try { server.close() } catch (_: IOException) { }
        connections.keys.forEach { it.close() }
    }

    private companion object {
        const val MAX_CONNECTIONS = 24
        const val MAX_UNPROVEN_PER_IP = 4
    }
}

/** The parent phone's side. One attempt; the owner creates a new one to try again. */
class LanClient(
    val address: InetSocketAddress,
    val topic: String,
    private val open: (InetSocketAddress) -> Socket,
    private val onConnected: (LanClient) -> Unit,
    private val onMessage: (LanClient, String) -> Unit,
    private val onClosed: (LanClient) -> Unit,
) {
    @Volatile private var line: LineSocket? = null
    @Volatile private var stopped = false
    @Volatile private var askedAt = 0L

    /** For how long messages have not been answered. A dead connection can look alive for minutes. */
    fun unansweredMs(): Long = askedAt.let { if (it == 0L) 0 else (System.nanoTime() - it) / 1_000_000 }

    fun start() {
        thread(isDaemon = true, name = "lan-client") {
            try {
                val l = LineSocket(open(address))
                line = l
                if (stopped) l.close()
                l.send(Frame("join", topic = topic, role = Role.PARENT.wire))
                onConnected(this)
                while (true) {
                    val frame = l.read() ?: break
                    if (frame.t == "msg" && frame.topic == topic) {
                        askedAt = 0
                        onMessage(this, frame.data ?: continue)
                    }
                }
            } catch (_: IOException) {
            } finally {
                line?.close()
                onClosed(this)
            }
        }
    }

    /** [answer]: the other phone will certainly answer. */
    fun send(data: String, answer: Boolean = true) {
        val l = line ?: return
        if (answer && askedAt == 0L) askedAt = System.nanoTime()
        l.send(Frame("msg", topic = topic, data = data))
    }

    fun close() {
        stopped = true
        line?.close()
    }
}

/** "192.0.2.7:47113" or "[2001:db8::1]:47113". Only literal addresses, so that a QR code cannot cause DNS lookups. */
fun parseHostPort(text: String): InetSocketAddress? {
    val port = text.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    val host = text.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
    val v4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    if (!v4.matches(host) && !(host.contains(':') && host.all { it in "0123456789abcdefABCDEF:.%" || it.isLetterOrDigit() })) return null
    return try { InetSocketAddress(java.net.InetAddress.getByName(host), port) } catch (_: IOException) { null }
}
