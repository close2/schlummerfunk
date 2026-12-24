package monster.hexe.schlummerfunk.monitor

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import monster.hexe.schlummerfunk.common.ListenerState
import monster.hexe.schlummerfunk.common.LogKind
import monster.hexe.schlummerfunk.common.Route
import monster.hexe.schlummerfunk.common.Settings
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.connection.Camera
import monster.hexe.schlummerfunk.connection.CameraConfig
import monster.hexe.schlummerfunk.connection.Rtc
import monster.hexe.schlummerfunk.connection.Session
import monster.hexe.schlummerfunk.protocol.Crypto
import monster.hexe.schlummerfunk.protocol.Ctl
import monster.hexe.schlummerfunk.protocol.Live
import monster.hexe.schlummerfunk.protocol.MicMeter
import monster.hexe.schlummerfunk.protocol.MotionDetector
import monster.hexe.schlummerfunk.protocol.PortMapper
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.SILENCE_DB
import monster.hexe.schlummerfunk.protocol.Signal
import monster.hexe.schlummerfunk.protocol.Signaling
import monster.hexe.schlummerfunk.protocol.Want
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/** What both roles have in common for the service. */
interface Monitor {
    fun start()
    /** [byUser]: on purpose, so nobody needs to be alarmed. */
    fun stop(byUser: Boolean = false)
    /** Twice per second. */
    fun tick(now: Long)
    fun onSignal(id: String, signal: Signal)
    fun onReachable(id: String)
    fun onNetworkChange(now: Long)
    fun onSettings(settings: Settings)
    fun onPairsChanged()
    /** The server has sent other addresses for STUN and relay. */
    fun onIceServers()
    fun fill(state: UiState): UiState
}

/** The phone in the child's room. Runs on the monitor thread. */
class BabyMonitor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val store: Store,
    private val signaling: Signaling,
    private val networks: Networks,
    private val log: EventLog,
    private val changed: () -> Unit,
) : Monitor, Session.Listener {
    private class Listener(val pair: StoredPair, val session: Session, val createdAt: Long) {
        var sharedKey: String? = null
        var lastHeard = createdAt
        var remote: AudioTrack? = null
        var want = Want()
        var talking = false
        var announced = false
        var watching = false
        var route = Route.NONE
    }

    private val mic = MicMeter { SystemClock.elapsedRealtime() }
    private val recognizer = SoundRecognizer(context)
    private var levels = 0
    private var lastAudible = 0L
    private val sound = SoundPlayer(context)
    private val talkVolume = TalkVolume(context)
    /** What this phone plays: the voice of the parents. */
    private val played = MicMeter { SystemClock.elapsedRealtime() }
    var playedLevel = SILENCE_DB
        private set
    private var loudest = SILENCE_DB
    private val sessions = LinkedHashMap<String, Listener>()
    /** Asked for by a parent phone that seems to be connected already. They replace the old session only when it has answered:
     *  the request alone could be an old one that somebody has recorded. */
    private val candidates = HashMap<String, Listener>()
    private var rtc: Rtc? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var camera: Camera? = null
    private var cameraConfig: CameraConfig? = null
    private var cameraBlockedUntil = 0L
    private var power = Power(null, true, false)
    private var level = SILENCE_DB
    private var ticks = 0
    private var beat = 0
    private var lastRebuild = 0L
    private var micWasOk = true
    private val router = Executors.newSingleThreadExecutor()
    private var mapper: PortMapper? = null
    private var lastRenewal = 0L

    private val motion = MotionDetector()
    @Volatile private var motionLevel = 0
    private var lastMotionFrame = 0L

    private val settings get() = store.data.settings
    private val videoAllowed get() = settings.allowVideo && MonitorService.cameraReady &&
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun start() {
        build()
    }

    private fun build() {
        val r = Rtc(context, Role.BABY, onPlayed = { pcm, rate, channels -> played.onSamples(pcm, rate, channels) }) { pcm, rate, channels ->
            mic.onSamples(pcm, rate, channels)
            recognizer.window.onSamples(pcm, rate, channels)
        }
        rtc = r
        audioSource = r.factory.createAudioSource(Rtc.babyAudioConstraints())
        audioTrack = r.factory.createAudioTrack("sound", audioSource)
    }

    private fun tearDown() {
        candidates.keys.toList().forEach(::dropCandidate)
        sessions.keys.toList().forEach { drop(it, "stopped") }
        releaseCamera()
        audioTrack?.dispose(); audioTrack = null
        audioSource?.dispose(); audioSource = null
        rtc?.dispose(); rtc = null
    }

    override fun stop(byUser: Boolean) {
        sessions.values.forEach { it.session.send(Signal(Signal.BYE, 1, 1, it.session.sid, it.session.peerSid, why = Signal.BY_USER.takeIf { byUser })) }
        tearDown()
        talkVolume.off()
        sound.stop()
        recognizer.close()
        val m = mapper
        router.execute { m?.closeAll() }
        router.shutdown()
    }

    private fun drop(id: String, why: String) {
        val l = sessions.remove(id) ?: return
        Diag.log("session with parent closed: $why")
        if (l.announced) log.add(LogKind.LEFT, l.pair.name)
        l.session.close()
        onTalking()
        applyWants()
        changed()
    }

    private fun dropCandidate(id: String) { candidates.remove(id)?.session?.close() }

    override fun onIceServers() {
        (sessions + candidates).forEach { (id, l) -> l.session.setServers(signaling.iceServers(id)) }
        sessions.values.forEach { if (it.session.controlOpen && workingRelayKey(it) != it.sharedKey) sendCaps(it) }
    }

    /** Only a key that the server accepts is passed on. */
    private fun workingRelayKey(l: Listener): String? =
        store.data.pairs.find { it.id == l.pair.id }?.relayKey?.takeIf { it.isNotEmpty() && signaling.hasRelay(l.pair.id) }

    override fun onSignal(id: String, signal: Signal) {
        val pair = store.data.pairs.find { it.id == id } ?: return
        val current = candidates[id]?.takeIf { it.session.peerSid == signal.sid } ?: sessions[id]
        if (signal.k == Signal.HELLO) {
            val r = rtc ?: return
            if (!signal.compatible) {
                signaling.send(id, Signal(Signal.OFFER, 1, 1, "outdated", signal.sid)) // tells the parent phone its problem
                return
            }
            if (current?.session?.peerSid == signal.sid) return current.session.repeatOffer()
            dropCandidate(id)
            val now = SystemClock.elapsedRealtime()
            val session = Session(scope, r, Role.BABY, Crypto.randomId(), settings.deviceName, signaling.iceServers(id), this)
            (if (id in sessions) candidates else sessions)[id] = Listener(pair, session, now)
            session.startAsBaby(signal.sid, audioTrack ?: return)
            changed()
            return
        }
        if (signal.k == Signal.RESTART && signal.sid != current?.session?.peerSid) {
            // From before a restart of this app: a new session is faster than a repair.
            signaling.send(id, Signal(Signal.BYE, 1, 1, Crypto.randomId(), signal.sid))
            return
        }
        if (current == null || signal.sid != current.session.peerSid || signal.to != current.session.sid) return
        if (signal.k == Signal.ANSWER && candidates[id] === current) { // knows our session, so it is the parent phone of right now
            candidates.remove(id)
            drop(id, "replaced")
            sessions[id] = current
        }
        current.session.onSignal(signal)
    }

    override fun onReachable(id: String) {} // the parent phone starts

    override fun onNetworkChange(now: Long) {
        lastRenewal = 0
        val m = mapper
        mapper = null
        if (m != null) router.execute { m.closeAll() }
    }

    override fun onSettings(settings: Settings) {
        applyWants()
        sessions.values.forEach(::sendCaps)
    }

    override fun onPairsChanged() {
        sessions.keys.filter { id -> store.data.pairs.none { it.id == id } }.forEach {
            dropCandidate(it)
            drop(it, "removed")
        }
    }

    override fun tick(now: Long) {
        ticks++
        if (ticks % 4 == 0) {
            power = readPower(context, power.hot)
            beat++
            val status = mic.status()
            // After a failure it must have delivered something before it counts as repaired.
            val ok = if (sessions.values.none { it.session.connected }) micWasOk else status == MicMeter.Status.OK && (micWasOk || mic.proven)
            if (ok != micWasOk) {
                micWasOk = ok
                if (!ok) log.add(LogKind.MIC_FAILED, detail = status.name)
                changed()
            }
            val message = Live(Live.HEARTBEAT, beat, power.percent, power.charging, power.hot,
                mic = if (ok) "ok" else status.name.lowercase(), video = cameraConfig != null, sound = sound.on)
            sessions.values.forEach { it.session.send(message) }
            sessions.values.forEach { l -> l.session.stats { s -> if (l.route != s.route) { l.route = s.route; changed() } } }
            if (power.hot && cameraConfig != null) {
                log.add(LogKind.HOT)
                applyWants()
                sessions.values.forEach { it.session.send(Ctl(Ctl.EVENT, name = "videoOff")) }
            }
            // The recorder died, or Android has muted it, for example because another app or a call took the microphone.
            // Muting usually ends by itself, but not after a crash of Android's audio service.
            if (!ok && status != MicMeter.Status.OK && (lastRebuild == 0L || now - lastRebuild > if (status == MicMeter.Status.DEAD) 60_000 else 300_000)) {
                Diag.log("microphone is $status, starting audio again")
                lastRebuild = now
                tearDown()
                build()
            }
            if (cameraConfig == null && cameraBlockedUntil in 1..now) { cameraBlockedUntil = 0; applyWants() }
        }
        sessions.entries.filter { (_, l) -> now - l.lastHeard > if (l.session.connected) 45_000 else 60_000 }.map { it.key }
            .forEach { drop(it, "silent") }
        candidates.filterValues { now - it.createdAt > 30_000 }.keys.toList().forEach(::dropCandidate)
        if (sound.tick(now)) changed()
        if (mapper != null && now - lastRenewal > 30 * 60_000) {
            lastRenewal = now
            val m = mapper
            router.execute { m?.renew() }
        }
    }

    /** Four times per second, faster than [tick]. */
    fun sendLevel() {
        level = mic.takeLevel()
        playedLevel = played.takeLevel()
        loudest = maxOf(loudest, playedLevel)
        val now = SystemClock.elapsedRealtime()
        val before = lastAudible
        if (level > AUDIBLE_DB) lastAudible = now
        // One more second after the last sound, so that the model hears all of it.
        if (now - lastAudible < 1200 && sessions.isNotEmpty()) {
            if (now - before > 2000) recognizer.quiet()
            if (++levels % 2 == 0) recognizer.listen()
        }
        val verdict = recognizer.verdict()
        val message = Live(Live.LEVEL, db = level, snd = verdict?.kind?.id, oth = true.takeIf { verdict?.other == true })
        sessions.values.forEach { it.session.send(message) }
    }

    // The camera serves the wishes of all parent phones together.

    private fun applyWants() {
        val now = SystemClock.elapsedRealtime()
        val wants = sessions.values.map { it.want }
        val watching = wants.filter { it.video }
        val needed = videoAllowed && !power.hot && now >= cameraBlockedUntil && wants.any { it.video || it.motion }
        val config = if (needed) CameraConfig(
            front = (watching + wants).first { it.video || it.motion }.camera == "front",
            torch = watching.any { it.torch }, boost = wants.any { it.boost }) else null
        motionLevel = wants.filter { it.motion }.maxOfOrNull { it.motionLevel } ?: 0
        if (config != null) {
            if (camera == null) createCamera()
            camera?.set(config)
        } else releaseCamera()
        cameraConfig = config
        for (l in sessions.values) {
            val on = config != null && l.want.video
            l.session.setVideo(if (on) videoTrack else null)
            if (on != l.watching) {
                l.watching = on
                if (on) log.add(LogKind.WATCHING, l.pair.name)
            }
        }
        changed()
    }

    private fun createCamera() {
        val r = rtc ?: return
        val source = r.factory.createVideoSource(false)
        source.adaptOutputFormat(1280, 720, 20)
        videoSource = source
        videoTrack = r.factory.createVideoTrack("picture", source).apply { addSink(motionSink) }
        motion.reset()
        camera = Camera(context, r.egl.eglBaseContext, source) {
            scope.launch {
                cameraBlockedUntil = SystemClock.elapsedRealtime() + 15_000
                log.add(LogKind.VIDEO_OFF)
                sessions.values.forEach { it.session.send(Ctl(Ctl.EVENT, name = "videoOff")) }
                applyWants()
            }
        }
    }

    private fun releaseCamera() {
        if (camera == null) return
        sessions.values.forEach { it.session.setVideo(null) }
        videoTrack?.removeSink(motionSink)
        camera?.dispose(); camera = null
        videoTrack?.dispose(); videoTrack = null
        videoSource?.dispose(); videoSource = null
        cameraConfig = null
    }

    private val motionSink = VideoSink { frame: VideoFrame ->
        val now = SystemClock.elapsedRealtime()
        val sensitivity = motionLevel
        if (sensitivity > 0 && now - lastMotionFrame >= 500) {
            lastMotionFrame = now
            if (motion.onImage(now, shrink(frame), sensitivity)) scope.launch {
                log.add(LogKind.MOTION)
                sessions.values.filter { it.want.motion }.forEach { it.session.send(Ctl(Ctl.EVENT, name = "motion")) }
            }
        }
    }

    private fun shrink(frame: VideoFrame): IntArray {
        val w = MotionDetector.WIDTH * 4
        val h = MotionDetector.HEIGHT * 4
        val small = frame.buffer.cropAndScale(0, 0, frame.buffer.width, frame.buffer.height, w, h)
        val yuv = small.toI420()
        small.release()
        val result = IntArray(MotionDetector.WIDTH * MotionDetector.HEIGHT)
        if (yuv != null) {
            val y = yuv.dataY
            for (row in 0 until h) for (col in 0 until w)
                result[row / 4 * MotionDetector.WIDTH + col / 4] += y.get(row * yuv.strideY + col).toInt() and 0xff
            yuv.release()
        }
        for (i in result.indices) result[i] /= 16
        return result
    }

    private companion object {
        /** Below the most sensitive setting of the parent phone nothing needs to be recognised. */
        const val AUDIBLE_DB = -66f
    }

    // Session.Listener

    private fun of(session: Session) = (sessions.values + candidates.values).find { it.session === session }

    override fun send(session: Session, signal: Signal) {
        of(session)?.let { signaling.send(it.pair.id, signal) }
    }

    override fun onLive(session: Session, message: Live) {
        of(session)?.lastHeard = SystemClock.elapsedRealtime()
    }

    override fun onControlOpen(session: Session) {
        val l = of(session) ?: return
        if (!l.announced) {
            l.announced = true
            log.add(LogKind.LISTENING, l.pair.name)
        }
        sendCaps(l)
        changed()
    }

    private fun sendCaps(l: Listener) {
        l.sharedKey = workingRelayKey(l)
        l.session.send(Ctl(Ctl.CAPS, videoAllowed = videoAllowed, hasFile = settings.soundFile.isNotEmpty(), relayKey = l.sharedKey))
    }

    override fun onCtl(session: Session, message: Ctl) {
        val l = of(session) ?: return
        l.lastHeard = SystemClock.elapsedRealtime()
        when (message.k) {
            Ctl.WANT -> {
                l.want = message.want ?: return
                applyWants()
            }
            Ctl.TALK -> {
                val on = message.on == true
                if (on && !l.talking) log.add(LogKind.TALK, l.pair.name)
                l.talking = on
                onTalking()
                l.remote?.setEnabled(on)
                changed()
            }
            Ctl.SOUND -> {
                if (message.on == true) sound.play(message.name ?: "white", message.volume ?: 50, message.minutes ?: 0,
                    settings.soundFile, SystemClock.elapsedRealtime())
                else sound.stop()
                changed()
            }
        }
    }

    private fun onTalking() {
        if (sessions.values.any { it.talking }) {
            loudest = SILENCE_DB
            talkVolume.on()
        } else if (talkVolume.off()) Diag.log("a parent has spoken, loudest $loudest dB")
    }

    override fun onTracks(session: Session, audio: AudioTrack?, video: VideoTrack?) {}

    override fun onState(session: Session, connected: Boolean, failed: Boolean) {
        val l = of(session) ?: return
        if (connected) {
            mic.reset()
            if (l.remote == null) l.remote = session.remoteAudio()?.apply { setEnabled(l.talking) }
        } else if (l.talking) { // nobody must be heard forever because "off" got lost
            l.talking = false
            onTalking()
            l.remote?.setEnabled(false)
        }
        changed()
    }

    override fun onLocalPort(session: Session, port: Int) {
        if (!settings.openPorts) return
        val (own, gateway) = networks.router() ?: return
        val m = mapper ?: PortMapper(own, gateway).also { mapper = it; lastRenewal = SystemClock.elapsedRealtime() }
        router.execute {
            val mapping = m.open(port)
            Diag.log("router port: ${if (mapping == null) "not possible" else "open"}")
            if (mapping != null) scope.launch { session.sendRouterCandidate(mapping.external.address.hostAddress!!, mapping.external.port) }
        }
    }

    override fun fill(state: UiState) = state.copy(
        listeners = sessions.values.filter { it.session.connected }.map { ListenerState(it.pair.id, it.pair.name, it.route, it.watching, it.talking) },
        micLevel = level.takeIf { sessions.values.any { it.session.connected } },
        micOk = micWasOk, cameraOn = cameraConfig != null, soundOn = sound.on, hot = power.hot,
    )
}
