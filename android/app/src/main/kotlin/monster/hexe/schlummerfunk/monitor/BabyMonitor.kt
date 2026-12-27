package monster.hexe.schlummerfunk.monitor

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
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
import monster.hexe.schlummerfunk.protocol.AlarmReason
import monster.hexe.schlummerfunk.protocol.BackupSender
import monster.hexe.schlummerfunk.protocol.BatteryWatch
import monster.hexe.schlummerfunk.protocol.Blobs
import monster.hexe.schlummerfunk.protocol.Crypto
import monster.hexe.schlummerfunk.protocol.Ctl
import monster.hexe.schlummerfunk.protocol.Escalation
import monster.hexe.schlummerfunk.protocol.FileMessage
import monster.hexe.schlummerfunk.protocol.FileReceiver
import monster.hexe.schlummerfunk.protocol.Live
import monster.hexe.schlummerfunk.protocol.MicMeter
import monster.hexe.schlummerfunk.protocol.MotionDetector
import monster.hexe.schlummerfunk.protocol.NoiseFilter
import monster.hexe.schlummerfunk.protocol.NoiseAlert
import monster.hexe.schlummerfunk.protocol.NoiseGate
import monster.hexe.schlummerfunk.protocol.PortMapper
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.SILENCE_DB
import monster.hexe.schlummerfunk.protocol.Signal
import monster.hexe.schlummerfunk.protocol.Signaling
import monster.hexe.schlummerfunk.protocol.SoundFile
import monster.hexe.schlummerfunk.protocol.SoundFloor
import monster.hexe.schlummerfunk.protocol.Want
import monster.hexe.schlummerfunk.protocol.isWebLink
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
    private val blobs: Blobs,
    private val notifier: Notifier,
    private val changed: () -> Unit,
) : Monitor, Session.Listener {
    private inner class Listener(val pair: StoredPair, val session: Session, val createdAt: Long) {
        val files = FileReceiver(blobs, { session.send(it) }, { it.kind == FileMessage.SOUND && it.size <= MonitorService.MAX_SOUND && store.data.files.size < MonitorService.MAX_SOUNDS }) { m ->
            store.update { d -> d.copy(files = d.files.filter { it.id != m.id } + SoundFile(m.id, m.name.substringBeforeLast('.').ifEmpty { "?" })) }
            sessions.values.forEach(::sendCaps)
        }
        var sharedKey: String? = null
        var lastHeard = createdAt
        var remote: AudioTrack? = null
        var want = Want()
        var talking = false
        var announced = false
        var watching = false
        var route = Route.NONE
        var relayUrl: String? = null
        val picture: Boolean get() = want.video && session.videoLimit != 0
    }

    private val mic = MicMeter { SystemClock.elapsedRealtime() }
    private val recognizer = SoundRecognizer(context)
    private var levels = 0
    private var lastAudible = 0L
    private val volume = MediaVolume(context, store)
    private val sound = SoundPlayer(context, scope, volume) {
        log.add(LogKind.SOUND_FAILED)
        sessions.values.forEach { it.session.send(Ctl(Ctl.EVENT, name = "soundFailed")) }
        changed()
    }
    /** For tests: the soothing sound really leaves this app. */
    val soothes: Boolean get() = sound.audible

    // Without a parent phone this phone listens itself, and calls or writes to somebody.
    private var ownMicrophone: OwnMicrophone? = null
    @Volatile private var ownHeardAt = -500L
    private var parentSeen = SystemClock.elapsedRealtime()
    private var alone = false
    private val noise = NoiseAlert()
    private val floor = SoundFloor()
    private val filter = NoiseFilter()
    private val escalation = Escalation()
    private val ownBattery = BatteryWatch()
    private var wasInCall = false
    private val quiet = Quiet(context, store)
    private var disturbance = Triple(false, emptyList<String>(), null as Long?)
    /** What this phone plays: the voice of the parents. */
    private val played = MicMeter { SystemClock.elapsedRealtime() }
    var playedLevel = SILENCE_DB
        private set
    private var loudest = SILENCE_DB
    private val sessions = LinkedHashMap<String, Listener>()
    /** Asked for by a parent phone that seems to be connected already. They replace the old session only when it has answered:
     *  the request alone could be an old one that somebody has recorded. */
    private val candidates = HashMap<String, Listener>()
    /** A browser may watch, but does not replace a parent phone: it never rings. */
    private val parentConnected get() = served.isNotEmpty() || sessions.values.any { !it.pair.viewer && it.session.connected }
    /** Parent phones that WebRTC does not reach get the sound through the server or the local network. */
    private val backups = HashMap<String, BackupSender>()
    private var served = emptySet<String>()
    @Volatile private var encoder: BackupEncoder? = null
    /** The last second. */
    private val recentLevels = ArrayDeque<Live>()
    /** Parents choose the camera, also for browsers. */
    private var chosen = Want()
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
    /** When the camera has delivered something. */
    @Volatile private var pictureAt = 0L
    private var movedAt = 0L

    /** Night light: percent, and when it goes off by itself. */
    private var light = 0
    private var lightUntil = 0L
    /** The user interface is on the screen, so there can be a light. */
    var visible = false

    private val settings get() = store.data.settings
    private val videoAllowed get() = settings.allowVideo && MonitorService.cameraReady &&
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun start() {
        build()
        checkQuiet()
    }

    private fun build() {
        mic.reset()
        val r = Rtc(context, Role.BABY, onPlayed = { pcm, rate, channels -> played.onSamples(pcm, rate, channels) }) { pcm, rate, channels ->
            heard(pcm, rate, channels, false)
        }
        rtc = r
        audioSource = r.factory.createAudioSource(Rtc.babyAudioConstraints())
        audioTrack = r.factory.createAudioTrack("sound", audioSource)
    }

    /** On an audio thread. */
    private fun heard(pcm: ByteArray, rate: Int, channels: Int, own: Boolean) {
        // For a moment both can record, and mixed up they would be noise.
        val now = SystemClock.elapsedRealtime()
        if (own) ownHeardAt = now else if (now - ownHeardAt < 500) return
        mic.onSamples(pcm, rate, channels)
        recognizer.window.onSamples(pcm, rate, channels)
        encoder?.onSamples(pcm, rate, channels)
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
        volume.talk = false
        quiet.off()
        sound.stop()
        ownMicrophone?.stop()
        ownMicrophone = null
        encoder?.stop()
        encoder = null
        recognizer.close()
        val m = mapper
        router.execute { m?.closeAll() }
        router.shutdown()
    }

    /** A paired phone is not connected. */
    val somebodyMissing: Boolean get() = store.data.pairs.any { it.role == Role.BABY && !it.viewer && sessions[it.id]?.session?.connected != true }

    private fun drop(id: String, why: String) {
        val l = sessions.remove(id) ?: return
        Diag.log("session with parent closed: $why")
        if (l.announced && id !in served) log.add(LogKind.LEFT, l.pair.name)
        l.files.close()
        l.session.close()
        onTalking()
        applyWants()
        changed()
    }

    private fun dropCandidate(id: String) { candidates.remove(id)?.session?.close() }

    /** A relay for everybody may be too busy for pictures. */
    private fun limitVideo() {
        var switched = false
        for ((id, l) in sessions) {
            val limit = Rtc.videoLimit ?: if (l.route == Route.RELAY) signaling.videoLimit(id, l.relayUrl) else null
            if (limit == l.session.videoLimit) continue
            Diag.log("relay limits the picture to ${limit ?: "-"} kbit/s")
            val before = l.picture
            l.session.videoLimit = limit
            if (l.picture != before) switched = true
        }
        if (switched) applyWants()
    }

    override fun onIceServers() {
        limitVideo()
        (sessions + candidates).forEach { (id, l) -> l.session.setServers(signaling.iceServers(id)) }
        sessions.values.forEach { if (it.session.controlOpen && workingRelayKey(it) != it.sharedKey) sendCaps(it) }
    }

    /** Only a key that the server accepts is passed on. */
    private fun workingRelayKey(l: Listener): String? =
        store.data.pairs.find { it.id == l.pair.id }?.relayKey?.takeIf { it.isNotEmpty() && signaling.keyAccepted(l.pair.id) }

    override fun onSignal(id: String, signal: Signal) {
        val pair = store.data.pairs.find { it.id == id } ?: return
        if (signal.k == Signal.ASK) return onAsk(pair, signal)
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

    private fun onAsk(pair: StoredPair, signal: Signal) {
        if (pair.viewer || !signal.compatible) return
        val now = SystemClock.elapsedRealtime()
        val sender = backups.getOrPut(pair.id) { BackupSender() }
        when (sender.onAsk(now, signal)) {
            BackupSender.Reply.NONE -> {}
            BackupSender.Reply.GREETING -> signaling.send(pair.id, sender.greeting(signal))
            BackupSender.Reply.SOUND -> checkBackups(now)
        }
    }

    private fun checkBackups(now: Long) {
        val new = backups.filterValues { it.active(now) }.keys.toSet()
        if (new == served) return
        fun name(id: String) = store.data.pairs.find { it.id == id }?.name.orEmpty()
        // Changing between WebRTC and the emergency path is neither coming nor going.
        fun elsewhere(id: String) = sessions[id]?.announced == true
        (new - served).filterNot(::elsewhere).forEach { log.add(LogKind.LISTENING, name(it)) }
        (served - new).filterNot(::elsewhere).forEach { log.add(LogKind.LEFT, name(it)) }
        Diag.log("emergency path for ${new.size} phones")
        served = new
        if (new.isEmpty()) {
            encoder?.stop()
            encoder = null
        } else if (encoder == null) {
            recentLevels.clear()
            encoder = BackupEncoder()
        }
        changed()
    }

    /** Once per second: what has happened since the last time. */
    private fun sendBackups(now: Long) {
        checkBackups(now)
        if (served.isEmpty()) return
        val live = listOf(heartbeat(mic.status())) + recentLevels
        recentLevels.clear()
        val (packets, adpcm) = encoder?.take() ?: (null to false)
        for (id in served) backups[id]?.let { signaling.send(id, it.sound(now, live, packets, adpcm)) }
    }

    private fun heartbeat(status: MicMeter.Status) = Live(Live.HEARTBEAT, beat, power.percent, power.charging, power.hot,
        mic = if (micWasOk) "ok" else status.name.lowercase(), video = cameraConfig != null, sound = sound.on, lit = light, vis = visible)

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
        backups.keys.retainAll { id -> store.data.pairs.any { it.id == id } }
        checkBackups(SystemClock.elapsedRealtime())
        sessions.keys.filter { id -> store.data.pairs.none { it.id == id } }.forEach {
            dropCandidate(it)
            drop(it, "removed")
        }
    }

    override fun tick(now: Long) {
        ticks++
        if (ticks % 4 == 0) {
            power = readPower(context, power.hot)
            checkQuiet()
            beat++
            val status = mic.status()
            val listening = (sessions.values.any { it.session.connected } || ownMicrophone != null) && !notifier.calling
            // After a failure it must have delivered something before it counts as repaired.
            val ok = if (!listening) micWasOk else status == MicMeter.Status.OK && (micWasOk || mic.proven)
            if (ok != micWasOk) {
                micWasOk = ok
                if (!ok) log.add(LogKind.MIC_FAILED, detail = status.name)
                changed()
            }
            limitVideo() // first, because it can switch off the camera
            val message = heartbeat(status)
            sessions.values.forEach { it.session.send(message.copy(lim = it.session.videoLimit)) }
            sessions.values.forEach { l -> l.session.stats { s -> l.relayUrl = s.relayUrl; if (l.route != s.route) { l.route = s.route; changed() } } }
            if (power.hot && cameraConfig != null) {
                log.add(LogKind.HOT)
                applyWants()
                sessions.values.forEach { it.session.send(Ctl(Ctl.EVENT, name = "videoOff")) }
            }
            // The recorder died, or Android has muted it, for example because another app or a call took the microphone.
            // Muting usually ends by itself, but not after a crash of Android's audio service.
            if (listening && !ok && status != MicMeter.Status.OK && (lastRebuild == 0L || now - lastRebuild > if (status == MicMeter.Status.DEAD) 60_000 else 300_000)) {
                Diag.log("microphone is $status, starting audio again")
                lastRebuild = now
                ownMicrophone?.stop() // the next tick starts it again
                ownMicrophone = null
                tearDown()
                build()
            }
            if (cameraConfig != null && now - pictureAt > 20_000) {
                Diag.log("the camera delivers nothing, starting it again")
                cameraBlockedUntil = now + 2_000
                applyWants()
            }
            if (light > 0 && lightUntil in 1..now) { light = 0; changed() }
            if (cameraConfig == null && cameraBlockedUntil in 1..now) { cameraBlockedUntil = 0; applyWants() }
        }
        sessions.entries.filter { (_, l) -> now - l.lastHeard > if (l.session.connected) 45_000 else 60_000 }.map { it.key }
            .forEach { drop(it, "silent") }
        candidates.filterValues { now - it.createdAt > 30_000 }.keys.toList().forEach(::dropCandidate)
        if (sound.tick(now)) changed()
        watchAlone(now)
        if (mapper != null && now - lastRenewal > 30 * 60_000) {
            lastRenewal = now
            val m = mapper
            router.execute { m?.renew() }
        }
    }

    /** The permission may be given, and an alarm clock be set, while this phone watches. */
    private fun checkQuiet() {
        if (settings.quietPhone) quiet.on() else quiet.off()
        val now = Triple(quiet.loud, quiet.gaps, quiet.alarmAt)
        if (now == disturbance) return
        disturbance = now
        sessions.values.forEach(::sendCaps)
        changed()
    }

    private fun watchAlone(now: Long) {
        val reach = settings.reach
        val connected = parentConnected
        if (connected) parentSeen = now
        val unpaired = store.data.pairs.none { it.role == Role.BABY && !it.viewer }
        val calling = notifier.inCall
        if (wasInCall && !calling) mic.reset() // Android had muted it
        wasInCall = calling

        val listen = reach.ready && !connected && (unpaired || now - parentSeen > 5_000)
        val recording = sessions.values.any { it.session.connected } // for a browser, and then we hear the same
        val wanted = listen || served.isNotEmpty()
        if (wanted && !recording && ownMicrophone == null) {
            mic.reset()
            ownMicrophone = OwnMicrophone { pcm, rate, channels -> heard(pcm, rate, channels, true) }
        } else if (!wanted || recording) {
            ownMicrophone?.stop()
            ownMicrophone = null
        }

        val delay = reach.delayMinutes * 60_000L
        val before = alone
        alone = listen && (unpaired || now - parentSeen >= delay)
        if (alone != before) changed()
        val reason = when {
            !alone || calling -> null
            noise.active -> AlarmReason.NOISE
            !micWasOk -> AlarmReason.MICROPHONE
            else -> null
        }
        // The noise itself has lasted a while already, and the parent phone was missing long enough.
        escalation.update(now, reason != null, 0, reach.repeatMinutes * 60_000L)?.let { round -> tell(reason!!, round) }
        // The baby probably sleeps, and a call is not silent.
        if (ticks % 4 == 0 && ownBattery.update(power.percent, power.charging) && alone) tell(AlarmReason.BABY_BATTERY, 0, calls = false)
    }

    private fun tell(reason: AlarmReason, round: Int, calls: Boolean = true) {
        val text = context.getString(MonitorService.alarmText(reason))
        notifier.send(settings.reach, "schlummerfunk: ${settings.babyName.ifEmpty { settings.deviceName }}: $text", round, calls = calls, quietly = true) { ok ->
            if (!ok) escalation.failed(SystemClock.elapsedRealtime())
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
        if (now - lastAudible < 1200 && (sessions.isNotEmpty() || served.isNotEmpty() || alone && settings.filterOthers)) {
            if (now - before > 2000) recognizer.quiet()
            if (++levels % 2 == 0) recognizer.listen()
        }
        val verdict = recognizer.verdict()
        val above = floor.onLevel(now, level, sound.on, sound.changedAt)
        val threshold = NoiseGate.threshold(settings.sensitivity)
        val counts = if (settings.filterOthers) filter.counts(now, level >= threshold, verdict) else level >= threshold
        noise.onLevel(now, level, threshold, above, counts, late = settings.filterOthers, baby = verdict?.kind?.human == true, patient = settings.quietLater)
        val message = Live(Live.LEVEL, db = level, snd = verdict?.kind?.id, oth = true.takeIf { verdict?.other == true }, flr = above)
        sessions.values.forEach { it.session.send(message) }
        recentLevels.addLast(message)
        if (recentLevels.size >= 4) sendBackups(now).also { recentLevels.clear() }
    }

    // The camera serves the wishes of all parent phones together.

    private fun applyWants() {
        val now = SystemClock.elapsedRealtime()
        val wants = sessions.values.sortedBy { it.pair.viewer }.map {
            if (it.pair.viewer) Want(it.picture, boost = chosen.boost, camera = chosen.camera) else it.want.copy(video = it.picture) }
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
            val on = config != null && l.picture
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
        source.adaptOutputFormat(Camera.WIDTH, Camera.HEIGHT, 20)
        videoSource = source
        videoTrack = r.factory.createVideoTrack("picture", source).apply { addSink(motionSink) }
        motion.reset()
        pictureAt = SystemClock.elapsedRealtime()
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
        pictureAt = now
        val sensitivity = motionLevel
        if (sensitivity > 0 && now - lastMotionFrame >= 500) {
            lastMotionFrame = now
            if (motion.onImage(now, shrink(frame), sensitivity)) scope.launch {
                log.add(LogKind.MOTION)
                movedAt = System.currentTimeMillis()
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
            if (l.pair.id !in served) log.add(LogKind.LISTENING, l.pair.name)
        }
        sendCaps(l)
        changed()
    }

    private fun sendCaps(l: Listener) {
        l.sharedKey = workingRelayKey(l)
        if (l.pair.viewer) return l.session.send(Ctl(Ctl.CAPS, videoAllowed = videoAllowed, name = settings.babyName.ifEmpty { null }))
        l.session.send(Ctl(Ctl.CAPS, videoAllowed = videoAllowed, hasFile = settings.soundFile.isNotEmpty(), relayKey = l.sharedKey,
            name = settings.babyName.ifEmpty { null }, symbol = settings.babySymbol.ifEmpty { null }, photo = settings.babyPhoto.ifEmpty { null },
            files = store.data.files, loud = disturbance.first, gaps = disturbance.second, alarmAt = disturbance.third, light = true))
    }

    override fun onCtl(session: Session, message: Ctl) {
        val l = of(session) ?: return
        l.lastHeard = SystemClock.elapsedRealtime()
        if (l.pair.viewer && message.k != Ctl.WANT) return
        when (message.k) {
            Ctl.WANT -> {
                l.want = message.want ?: return
                if (!l.pair.viewer) chosen = l.want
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
                val name = message.name ?: "white"
                val source = when (name) {
                    "app" -> SoundPlayer.Source.App
                    "link" -> message.link?.takeIf(::isWebLink)?.let(SoundPlayer.Source::Link)
                    "file" -> (if (message.file == null) settings.soundFile.ifEmpty { null }?.let(Uri::parse)
                        else store.data.files.find { it.id == message.file }?.let { Uri.fromFile(blobs.file(it.id)) })?.let(SoundPlayer.Source::File)
                    else -> SoundPlayer.Source.Noise(name)
                }
                when {
                    message.on != true -> sound.stop()
                    name == "next" -> sound.next()
                    source == null -> session.send(Ctl(Ctl.EVENT, name = "soundFailed"))
                    else -> sound.play(source, message.volume ?: 50, message.minutes ?: 0, SystemClock.elapsedRealtime())
                }
                changed()
            }
            Ctl.LIGHT -> {
                val before = light
                light = (message.volume ?: 0).coerceIn(0, 100)
                lightUntil = message.minutes?.takeIf { it in 1..1440 }?.let { SystemClock.elapsedRealtime() + it * 60_000L } ?: 0
                if (before == 0 && light > 0) log.add(LogKind.LIGHT, l.pair.name)
                changed()
            }
            Ctl.GET -> settings.babyPhoto.takeIf { it == message.file && blobs.has(it) }?.let {
                val file = blobs.file(it)
                session.sendFile(FileMessage(FileMessage.FILE, it, FileMessage.PHOTO, size = file.length()), file)
            }
            Ctl.DELETE -> {
                val id = message.file ?: return
                if (store.data.files.none { it.id == id }) return
                sound.stop()
                blobs.delete(id)
                store.update { d -> d.copy(files = d.files.filter { it.id != id }) }
                sessions.values.forEach(::sendCaps)
            }
        }
    }

    private fun onTalking() {
        if (sessions.values.any { it.talking }) {
            loudest = SILENCE_DB
            sound.ducked = true // first, because the volume also makes other apps louder
            volume.talk = true
        } else if (volume.talk) {
            volume.talk = false
            sound.ducked = false
            Diag.log("a parent has spoken, loudest $loudest dB")
        }
    }

    override fun onFile(session: Session, message: FileMessage) { of(session)?.takeIf { !it.pair.viewer }?.files?.onMessage(message) }
    override fun onFileData(session: Session, data: ByteArray) { of(session)?.takeIf { !it.pair.viewer }?.files?.onData(data) }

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
        listeners = sessions.values.filter { it.session.connected }.map { ListenerState(it.pair.id, it.pair.name, it.route, it.watching, it.talking, it.pair.viewer) } +
            store.data.pairs.filter { it.id in served && sessions[it.id]?.session?.connected != true }.map { ListenerState(it.id, it.name, Route.BACKUP, watching = false, talking = false) },
        micLevel = level.takeIf { ownMicrophone != null || sessions.values.any { it.session.connected } }, alone = alone,
        micOk = micWasOk, cameraOn = cameraConfig != null, soundOn = sound.on, hot = power.hot,
        light = light, noisy = noise.active, movedAt = movedAt, battery = power.percent, charging = power.charging,
    )
}
