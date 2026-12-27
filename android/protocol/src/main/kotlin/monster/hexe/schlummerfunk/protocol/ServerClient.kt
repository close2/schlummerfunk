package monster.hexe.schlummerfunk.protocol

import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Keeps one connection to the server open for as long as it runs, whatever happens.
 * All callbacks run in [scope], which must be single threaded.
 */
class ServerClient(
    private val scope: CoroutineScope,
    val url: String,
    private val relayKey: String?,
    private val listener: Listener,
) {
    interface Listener {
        fun onServerState(client: ServerClient, connected: Boolean)
        fun onPeer(client: ServerClient, topic: String, online: Boolean)
        fun onMessage(client: ServerClient, topic: String, data: String)
        /** [video]: see [Frame.video]. */
        fun onIceServers(client: ServerClient, servers: List<IceServer>, relay: Boolean, video: Int?)
        /** The relay for everybody has another limit now. */
        fun onVideoLimit(client: ServerClient, video: Int)
        fun onServerError(client: ServerClient, code: String, topic: String? = null)
        /** The operator has more servers, which can take over. */
        fun onOtherServers(client: ServerClient, urls: List<String>)
    }

    private val topics = LinkedHashMap<String, Role>()
    private var socket: WebSocket? = null
    private var heardAt = 0L
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    var connected = false
        private set

    /** Somebody waits for the other phone. Then a dead connection must be noticed sooner, and it must be clear whether the server answers. */
    var urgent = false
        set(value) {
            if (value && !field) urgentSince = now()
            field = value
        }
    private var urgentSince = 0L

    /** The server has answered within this time. */
    fun heardWithin(ms: Long): Boolean = connected && now() - heardAt <= ms

    fun start() {
        if (job == null) job = scope.launch { run() }
    }

    fun stop() {
        job?.cancel()
        job = null
        drop()
    }

    fun join(topic: String, role: Role) {
        topics[topic] = role
        send(Frame("join", topic = topic, role = role.wire))
    }

    fun leave(topic: String) {
        topics.remove(topic)
        send(Frame("leave", topic = topic))
    }

    /** [late]: worthless if it arrives late, so it does not join a queue. */
    fun send(topic: String, data: String, late: Boolean = true) {
        if (!late && (socket?.queueSize() ?: 0) > MAX_QUEUE) return
        send(Frame("msg", topic = topic, data = data))
    }

    /** After a network change the old connection is dead, but nobody tells. */
    fun reconnect() {
        drop()
        wake.trySend(Unit)
    }

    private fun send(frame: Frame) {
        if (connected) socket?.send(frame.encode())
    }

    private fun drop() {
        socket?.cancel()
        socket = null
        if (connected) {
            connected = false
            listener.onServerState(this, false)
        }
    }

    private suspend fun run() {
        var pause = FIRST_PAUSE
        while (scope.isActive) {
            if (session()) pause = FIRST_PAUSE
            withTimeoutOrNull(spread(pause)) { wake.receive() }
            pause = (pause * 2).coerceAtMost(LONGEST_PAUSE)
        }
    }

    /** Returns true if the server was reached. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun session(): Boolean {
        val request = try {
            // OkHttp wants http(s) for requests built from HttpUrl but accepts ws(s) strings.
            Request.Builder().url(url.trimEnd('/') + "/v1/ws").build()
        } catch (_: IllegalArgumentException) {
            delay(15_000)
            return false
        }
        val closed = CompletableDeferred<Unit>()
        val frames = Channel<Frame>(1000) // more than that comes only from a hostile server
        val ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length <= 256 * 1024) Frame.decode(text)?.let { frames.trySend(it) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                frames.close()
                closed.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                frames.close()
                closed.complete(Unit)
            }
        })
        socket = ws
        var reached = false
        try {
            var lastPing = 0L
            var nextIce = 0L
            var relay: Boolean? = null
            var lastHeard = now()
            while (true) {
                val next = select {
                    frames.onReceiveCatching { it }
                    onTimeout(1000) { null }
                }
                if (socket !== ws || next?.isClosed == true) return reached
                val time = now()
                next?.getOrNull()?.let {
                    lastHeard = time
                    heardAt = time
                    if (it.t == "welcome") {
                        reached = true
                        connected = true
                        topics.forEach { (topic, role) -> send(Frame("join", topic = topic, role = role.wire)) }
                        listener.onServerState(this, true)
                        listener.onOtherServers(this, it.others.orEmpty())
                    } else {
                        // The relay credentials expire after a day. If the server was busy, ask earlier.
                        if (it.t == "ice") relay = it.relay
                        if (it.t == "relay" && it.relay != relay) nextIce = time // switched on or off
                        if (it.t == "ice") nextIce = time + if (relayKey != null && it.relay != true) ICE_RETRY else ICE_REFRESH
                        // One bad message must not end the connection for the whole night.
                        try { handle(it) } catch (e: RuntimeException) { listener.onServerError(this, "message ${it.t}: $e") }
                    }
                }
                if (time - lastHeard > SILENCE_LIMIT || urgent && connected && time - maxOf(lastHeard, urgentSince) > URGENT_SILENCE) return reached
                if (!connected) continue
                if (time - lastPing >= if (urgent) URGENT_PING else PING_PAUSE) {
                    lastPing = time
                    send(Frame("ping"))
                }
                if (time >= nextIce) {
                    nextIce = time + ICE_RETRY
                    send(Frame("ice", relayKey = relayKey))
                }
            }
        } finally {
            ws.cancel()
            if (socket === ws) drop()
        }
    }

    private fun handle(frame: Frame) {
        when (frame.t) {
            "peer" -> listener.onPeer(this, frame.topic ?: return, frame.online == true)
            "msg" -> listener.onMessage(this, frame.topic ?: return, frame.data ?: return)
            "ice" -> listener.onIceServers(this, frame.servers.orEmpty(), frame.relay == true, frame.video)
            "relay" -> listener.onVideoLimit(this, frame.video ?: return)
            "error" -> listener.onServerError(this, frame.code ?: "unknown", frame.topic)
        }
    }

    private fun now() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) + 1

    companion object {
        const val PING_PAUSE = 25_000L
        const val SILENCE_LIMIT = 40_000L
        /** With at least two unanswered pings before the end. */
        const val URGENT_PING = 5_000L
        const val URGENT_SILENCE = 15_000L
        const val FIRST_PAUSE = 2_000L
        const val LONGEST_PAUSE = 15_000L
        /** Bytes. */
        private const val MAX_QUEUE = 32_000L

        /** Somewhere between half and all of it: after a restart of the server not all phones must come back in the same moment. */
        fun spread(pause: Long): Long = Random.nextLong(pause / 2, pause + 1)

        const val ICE_REFRESH = 6 * 3600_000L
        const val ICE_RETRY = 10 * 60_000L

        private val http by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .build()
        }
    }
}
