package monster.hexe.schlummerfunk.connection

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import monster.hexe.schlummerfunk.common.Route
import monster.hexe.schlummerfunk.monitor.Diag
import monster.hexe.schlummerfunk.protocol.Ctl
import monster.hexe.schlummerfunk.protocol.FileMessage
import monster.hexe.schlummerfunk.protocol.IceServer
import monster.hexe.schlummerfunk.protocol.Live
import monster.hexe.schlummerfunk.protocol.PROTOCOL_MIN_VERSION
import monster.hexe.schlummerfunk.protocol.PROTOCOL_VERSION
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.Signal
import monster.hexe.schlummerfunk.protocol.SignalSequence
import monster.hexe.schlummerfunk.protocol.Wire
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RTCStatsReport
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack

/**
 * One WebRTC connection between a baby phone and a parent phone.
 * All methods and callbacks run in [scope], which must be single threaded.
 */
class Session(
    private val scope: CoroutineScope,
    private val rtc: Rtc,
    private val role: Role,
    val sid: String,
    private val deviceName: String,
    private var servers: List<IceServer>,
    private val listener: Listener,
) : PeerConnection.Observer {
    interface Listener {
        fun send(session: Session, signal: Signal)
        fun onLive(session: Session, message: Live)
        fun onCtl(session: Session, message: Ctl)
        fun onControlOpen(session: Session)
        fun onTracks(session: Session, audio: AudioTrack?, video: VideoTrack?)
        fun onState(session: Session, connected: Boolean, failed: Boolean)
        /** A UDP port of this phone in the local network, for the router. */
        fun onLocalPort(session: Session, port: Int) {}
        fun onFile(session: Session, message: FileMessage) {}
        fun onFileData(session: Session, data: ByteArray) {}
    }

    data class Stats(val audioPackets: Long, val route: Route, val rttMs: Int?, val lost: Long, val relayUrl: String?)

    private val pc: PeerConnection = checkNotNull(rtc.factory.createPeerConnection(Rtc.configuration(servers), this)
        ?: rtc.factory.createPeerConnection(Rtc.configuration(emptyList()), this)) { "no peer connection" }
    private val live = channel("live", 0, reliable = false)
    private val ctl = channel("ctl", 1, reliable = true)
    private val file = channel("file", 2, reliable = true)
    private var sending: Job? = null
    private val sequence = SignalSequence()
    private var closed = false
    // Asking WebRTC for its transceivers disposes all objects it returned earlier, including those of addTransceiver.
    // Therefore they are fetched only once and kept.
    private var audio: RtpTransceiver? = null
    private var video: RtpTransceiver? = null
    private val audioSender: RtpSender? get() = audio?.sender
    private val videoSender: RtpSender? get() = video?.sender
    private var remoteReady = false
    private val waiting = mutableListOf<IceCandidate>()

    /** Session id of the other phone. */
    var peerSid: String? = null
    private var offerNumber = 0
    private var lastOffer: String? = null
    private var answeredOffer = 0
    private var lastAnswer: String? = null

    var connected = false
        private set
    var controlOpen = false
        private set

    private fun channel(label: String, id: Int, reliable: Boolean): DataChannel {
        val dc = pc.createDataChannel(label, DataChannel.Init().apply {
            negotiated = true
            this.id = id
            if (!reliable) { ordered = false; maxRetransmits = 0 }
        })
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {
                val open = dc.state() == DataChannel.State.OPEN
                post {
                    if (label == "ctl") {
                        controlOpen = open
                        if (open) listener.onControlOpen(this@Session)
                    }
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.data.remaining() > 16_384) return
                if (label == "file" && buffer.binary) {
                    val data = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                    return post { listener.onFileData(this@Session, data) }
                }
                val text = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }.decodeToString()
                post {
                    if (label == "file") Wire.decode(FileMessage.serializer(), text)?.let { listener.onFile(this@Session, it) }
                    else if (label == "live") Wire.decode(Live.serializer(), text)?.let { listener.onLive(this@Session, it) }
                    else Wire.decode(Ctl.serializer(), text)?.let { listener.onCtl(this@Session, it) }
                }
            }
        })
        return dc
    }

    /** WebRTC calls back on its own threads. (Not named "run": in anonymous objects that would be Kotlin's own function.) */
    private fun post(block: () -> Unit) {
        scope.launch { if (!closed) block() }
    }

    private fun signal(kind: String) = Signal(kind, PROTOCOL_VERSION, PROTOCOL_MIN_VERSION, sid, peerSid)

    fun send(signal: Signal) = listener.send(this, sequence.number(signal))
    fun send(message: Live) = send(live, Wire.json.encodeToString(Live.serializer(), message))
    fun send(message: FileMessage) = send(file, Wire.json.encodeToString(FileMessage.serializer(), message))

    /** Slowly enough that sound and heartbeat are not held up. The other phone answers when it is complete. */
    fun sendFile(message: FileMessage, from: File, progress: (Int) -> Unit = {}) {
        sending?.cancel()
        sending = scope.launch {
            try {
                val input = withContext(Dispatchers.IO) { from.inputStream() }
                input.use {
                    if (closed) return@launch
                    send(message)
                    val block = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        val n = withContext(Dispatchers.IO) { input.read(block) }
                        if (n <= 0) return@launch
                        for (at in 0 until n step 16_000) {
                            // Checked again after every pause: a closed channel must not be touched.
                            while (!closed && file.bufferedAmount() > 128 * 1024) delay(20)
                            if (closed || file.state() != DataChannel.State.OPEN) return@launch
                            file.send(DataChannel.Buffer(ByteBuffer.wrap(block, at, minOf(16_000, n - at)).slice(), true))
                        }
                        sent += n
                        progress((sent * 100 / message.size).toInt())
                    }
                }
            } catch (e: IOException) { Diag.log("file cannot be sent: ${e.javaClass.simpleName}") }
        }
    }

    fun send(message: Ctl) = send(ctl, Wire.json.encodeToString(Ctl.serializer(), message))

    private fun send(channel: DataChannel, text: String) {
        if (!closed && channel.state() == DataChannel.State.OPEN) channel.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false))
    }

    /**
     * They arrive after the connection to the server, and are renewed later. WebRTC uses them from the next repair on.
     * If the phones are not connected by then, they probably need them, for example the relay.
     */
    fun setServers(new: List<IceServer>) {
        if (closed || new == servers || new.isEmpty()) return
        servers = new
        if (!pc.setConfiguration(Rtc.configuration(new))) return Diag.log("new ice servers refused")
        if (connected) return
        scope.launch {
            delay(if (role == Role.BABY) 2000 else 3000) // in the local network it is faster
            if (closed || connected || servers !== new || peerSid == null) return@launch
            if (role == Role.BABY) offer(true) else askForRepair()
        }
    }

    fun askForRepair() = send(signal(Signal.RESTART))

    // Baby phone

    fun startAsBaby(peerSid: String, microphone: AudioTrack) {
        this.peerSid = peerSid
        val both = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("baby"))
        val out = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("baby"))
        audio = pc.addTransceiver(microphone, both)
        video = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, out)
        offer(false)
    }

    /** Null switches the picture off for this parent phone. */
    fun setVideo(track: VideoTrack?) {
        if (!closed) videoSender?.setTrack(track, false)
    }

    fun offer(iceRestart: Boolean) {
        val constraints = MediaConstraints()
        if (iceRestart) constraints.mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        val number = ++offerNumber
        pc.createOffer(sdp("create offer") { description ->
            if (number != offerNumber) return@sdp
            pc.setLocalDescription(sdp("set offer") {
                if (number != offerNumber) return@sdp
                lastOffer = description!!.description
                repeatOffer()
            }, description)
        }, constraints)
    }

    fun repeatOffer() {
        lastOffer?.let { send(signal(Signal.OFFER).copy(sdp = it, re = offerNumber, name = deviceName)) }
    }

    private fun onAnswer(signal: Signal) {
        if (signal.re != offerNumber || pc.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) return
        pc.setRemoteDescription(sdp("set answer") {
            remoteReady()
            limitBandwidth()
        }, SessionDescription(SessionDescription.Type.ANSWER, signal.sdp ?: return))
    }

    /** In kbit/s. The relay lets no more through. Null: no limit. */
    var videoLimit: Int? = null
        set(value) {
            if (field == value) return
            field = value
            if (!closed) limitBandwidth()
        }

    /** Sound goes first when the network is weak. */
    private fun limitBandwidth() {
        audioSender?.let { s ->
            val p = s.parameters
            p.encodings.forEach { it.maxBitrateBps = 32_000; it.bitratePriority = 4.0; it.networkPriority = 3 }
            s.parameters = p
        }
        videoSender?.let { s ->
            val p = s.parameters
            val kbps = (videoLimit ?: MAX_VIDEO).coerceIn(MIN_VIDEO, MAX_VIDEO)
            p.encodings.forEach {
                it.maxBitrateBps = kbps * 1000; it.bitratePriority = 0.5; it.networkPriority = 0
                it.scaleResolutionDownBy = if (kbps < 500) 2.0 else 1.0 // a small sharp picture is better than a large blurred one
            }
            s.parameters = p
        }
    }

    fun remoteAudio(): AudioTrack? = audio?.receiver?.track() as? AudioTrack

    // Parent phone

    fun onOffer(signal: Signal) {
        peerSid = signal.sid
        val number = signal.re ?: return
        if (number == answeredOffer) {
            lastAnswer?.let { send(signal(Signal.ANSWER).copy(sdp = it, re = number)) } // the answer was lost
            return
        }
        if (number < answeredOffer) return
        answeredOffer = number
        lastAnswer = null
        pc.setRemoteDescription(sdp("set offer") {
            remoteReady()
            if (audio == null) {
                val all = pc.transceivers
                audio = all.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO }
                video = all.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
                audio?.direction = RtpTransceiver.RtpTransceiverDirection.SEND_RECV
            }
            pc.createAnswer(sdp("create answer") { description ->
                pc.setLocalDescription(sdp("set answer") {
                    if (number != answeredOffer) return@sdp
                    lastAnswer = description!!.description
                    send(signal(Signal.ANSWER).copy(sdp = lastAnswer, re = number))
                    listener.onTracks(this, audio?.receiver?.track() as? AudioTrack, video?.receiver?.track() as? VideoTrack)
                }, description)
            }, MediaConstraints())
        }, SessionDescription(SessionDescription.Type.OFFER, signal.sdp ?: return))
    }

    /** The track exists only while the button is held, so the microphone is off otherwise. */
    fun setTalk(track: AudioTrack?) {
        if (!closed) audioSender?.setTrack(track, false)
    }

    // Both

    fun onSignal(signal: Signal) {
        when (signal.k) {
            Signal.OFFER -> if (role == Role.PARENT) onOffer(signal)
            Signal.ANSWER -> if (role == Role.BABY) onAnswer(signal)
            Signal.RESTART -> if (role == Role.BABY) offer(true)
            Signal.CANDIDATE -> {
                val c = IceCandidate(signal.mid.orEmpty(), signal.mline ?: 0, signal.cand ?: return)
                if (remoteReady) pc.addIceCandidate(c) else if (waiting.size < 200) waiting += c
            }
        }
    }

    private fun remoteReady() {
        remoteReady = true
        waiting.forEach { pc.addIceCandidate(it) }
        waiting.clear()
    }

    private fun sdp(what: String, done: (SessionDescription?) -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = post { done(description) }
        override fun onSetSuccess() = post { done(null) }
        override fun onCreateFailure(error: String?) = Diag.log("$what: $error")
        override fun onSetFailure(error: String?) = Diag.log("$what: $error")
    }

    fun sendCandidate(candidate: IceCandidate) =
        send(signal(Signal.CANDIDATE).copy(cand = candidate.sdp, mid = candidate.sdpMid, mline = candidate.sdpMLineIndex))

    /** Tells the other phone about the port that the router has opened for [internalPort]. */
    fun sendRouterCandidate(address: String, port: Int) =
        sendCandidate(IceCandidate("0", 0, "candidate:7361 1 udp 1677729535 $address $port typ srflx raddr 0.0.0.0 rport 0"))

    fun stats(done: (Stats) -> Unit) {
        if (!closed) pc.getStats { report -> post { done(read(report)) } }
    }

    private fun read(report: RTCStatsReport): Stats {
        val all = report.statsMap
        val audio = all.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }
        fun number(v: Any?) = (v as? Number)?.toLong() ?: 0
        val transport = all.values.firstOrNull { it.type == "transport" }
        val pair = (transport?.members?.get("selectedCandidatePairId") as? String)?.let(all::get)
        val local = (pair?.members?.get("localCandidateId") as? String)?.let(all::get)?.members
        val remote = (pair?.members?.get("remoteCandidateId") as? String)?.let(all::get)?.members
        val types = listOf(local?.get("candidateType"), remote?.get("candidateType"))
        val route = when {
            pair == null -> Route.NONE
            "relay" in types -> Route.RELAY
            types.all { it == "host" } && isLocal(remote?.get("address") as? String ?: remote?.get("ip") as? String) -> Route.LOCAL
            types.all { it == "host" || it == "prflx" } && isLocal(remote?.get("address") as? String ?: remote?.get("ip") as? String) -> Route.LOCAL
            else -> Route.DIRECT
        }
        return Stats(number(audio?.members?.get("packetsReceived")), route,
            (pair?.members?.get("currentRoundTripTime") as? Number)?.let { (it.toDouble() * 1000).toInt() }, number(audio?.members?.get("packetsLost")),
            local?.get("url") as? String)
    }

    private fun isLocal(ip: String?): Boolean {
        if (ip.isNullOrEmpty()) return false
        val a = try { java.net.InetAddress.getByName(ip) } catch (_: java.io.IOException) { return false }
        return a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress || (a.address.size == 16 && (a.address[0].toInt() and 0xfe) == 0xfc)
    }

    fun close() {
        if (closed) return
        closed = true
        live.unregisterObserver()
        ctl.unregisterObserver()
        file.unregisterObserver()
        sending?.cancel()
        live.dispose()
        ctl.dispose()
        file.dispose()
        pc.dispose()
    }

    override fun onConnectionChange(state: PeerConnection.PeerConnectionState) = post {
        Diag.log("session ${sid.take(4)}: $state")
        connected = state == PeerConnection.PeerConnectionState.CONNECTED
        listener.onState(this, connected, state == PeerConnection.PeerConnectionState.FAILED)
    }

    override fun onIceCandidate(candidate: IceCandidate) = post {
        sendCandidate(candidate)
        val parts = candidate.sdp.split(' ')
        // candidate:<foundation> <component> udp <priority> <address> <port> typ host
        if (parts.size > 7 && parts[2].equals("udp", true) && parts[7] == "host" && '.' in parts[4] && isLocal(parts[4]))
            parts[5].toIntOrNull()?.let { listener.onLocalPort(this, it) }
    }

    override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
    override fun onAddStream(stream: MediaStream?) {}
    override fun onRemoveStream(stream: MediaStream?) {}
    override fun onDataChannel(channel: DataChannel?) {}
    override fun onRenegotiationNeeded() {}

    private companion object {
        // kbit/s
        const val MAX_VIDEO = 1000
        const val MIN_VIDEO = 100
    }
}
