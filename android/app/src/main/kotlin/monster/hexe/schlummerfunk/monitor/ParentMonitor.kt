package monster.hexe.schlummerfunk.monitor

import android.content.Context
import android.os.SystemClock
import android.net.Uri
import android.view.Surface
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.BabyState
import monster.hexe.schlummerfunk.common.Heard
import monster.hexe.schlummerfunk.common.LogKind
import monster.hexe.schlummerfunk.common.Playback
import monster.hexe.schlummerfunk.common.Ringing
import monster.hexe.schlummerfunk.common.Route
import monster.hexe.schlummerfunk.common.Settings
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.connection.Rtc
import monster.hexe.schlummerfunk.connection.Session
import monster.hexe.schlummerfunk.protocol.AlarmBook
import monster.hexe.schlummerfunk.protocol.AlertPause
import monster.hexe.schlummerfunk.protocol.AlarmReason
import monster.hexe.schlummerfunk.protocol.BackupAsker
import monster.hexe.schlummerfunk.protocol.BackupSwitch
import monster.hexe.schlummerfunk.protocol.BatteryWatch
import monster.hexe.schlummerfunk.protocol.Blobs
import monster.hexe.schlummerfunk.protocol.Ctl
import monster.hexe.schlummerfunk.protocol.Escalation
import monster.hexe.schlummerfunk.protocol.Fault
import monster.hexe.schlummerfunk.protocol.FileMessage
import monster.hexe.schlummerfunk.protocol.FileReceiver
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.LinkWatch
import monster.hexe.schlummerfunk.protocol.Live
import monster.hexe.schlummerfunk.protocol.MicMeter
import monster.hexe.schlummerfunk.protocol.NoiseFilter
import monster.hexe.schlummerfunk.protocol.NoiseAlert
import monster.hexe.schlummerfunk.protocol.NoiseGate
import monster.hexe.schlummerfunk.protocol.OpusPackets
import monster.hexe.schlummerfunk.protocol.PlayWatch
import monster.hexe.schlummerfunk.protocol.PROTOCOL_MIN_VERSION
import monster.hexe.schlummerfunk.protocol.PROTOCOL_VERSION
import monster.hexe.schlummerfunk.protocol.ParentLink
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.Signal
import monster.hexe.schlummerfunk.protocol.SignalSequence
import monster.hexe.schlummerfunk.protocol.Signaling
import monster.hexe.schlummerfunk.protocol.SoundFile
import monster.hexe.schlummerfunk.protocol.SoundKind
import monster.hexe.schlummerfunk.protocol.Verdict
import monster.hexe.schlummerfunk.protocol.Want
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.MediaConstraints
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

/** The phone of the parents: plays the sound and watches over everything. Runs on the monitor thread. */
class ParentMonitor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val store: Store,
    private val signaling: Signaling,
    private val log: EventLog,
    private val blobs: Blobs,
    private val notifier: Notifier,
    /** Continues after the system has ended the app: a missing connection is then never just a wrong setup. */
    private val resumed: Boolean = false,
    /** This phone has any network. */
    private val online: () -> Boolean = { true },
    private val changed: () -> Unit,
) : Monitor {
    private val babies = LinkedHashMap<String, Baby>()
    private val alarms = AlarmBook()
    private val expiry = HashMap<Pair<String, AlarmReason>, Long>()
    private val player = AlarmPlayer(context)
    private val ownBattery = BatteryWatch()
    private var rtc: Rtc? = null
    private val voice = MicMeter { SystemClock.elapsedRealtime() }
    private val output = Output(context)
    private var external: String? = null
    private var mutedSince = 0L
    private var disturbedSince = 0L
    private val notifications = context.getSystemService(android.app.NotificationManager::class.java)
    /** The headphones or the like that the parents know about. */
    private var knownOutput: String? = null
    private var outputSince = 0L
    private var outputGoneAt = 0L
    @Volatile private var playedAt = 0L
    private val playWatch = PlayWatch()
    private var ticks = 0
    private var beat = 0
    var ringing: List<Pair<String, AlarmReason>> = emptyList()
        private set
    /** For tests. */
    val tone: AlarmPlayer.Tone get() = player.tone
    private var testUntil = 0L
    private val escalation = Escalation()

    private val settings get() = store.data.settings

    override fun start() {
        build()
        knownOutput = output.external()
        nobodyWatches() // left over from a crash
        onPairsChanged()
    }

    /** The user interface is gone: camera and light of the baby phone must not stay on. */
    fun nobodyWatches() = store.data.pairs.filter { it.role == Role.PARENT && it.want.video }.forEach { setWant(it.id, it.want.copy(video = false)) }

    private fun build() {
        rtc = Rtc(context, Role.PARENT, onPlayed = { _, _, _ -> playedAt = SystemClock.elapsedRealtime() }) { pcm, rate, channels -> voice.onSamples(pcm, rate, channels) }
    }

    /**
     * WebRTC gives up playing for good after one error, and everything else would still look fine.
     * Therefore it has to prove all the time that it plays.
     */
    private fun checkPlayback(now: Long) {
        if (playWatch.restart(now, babies.values.any { it.link.state == ParentLink.State.CONNECTED }, playedAt)) {
            Diag.log("nothing is played, starting audio again")
            babies.values.forEach { it.beforeRebuild() }
            rtc?.dispose()
            build()
            babies.values.forEach { it.afterRebuild(now) }
        }
        babies.values.forEach { it.checkBackupPlayback(now) }
        if (alarms.set("", AlarmReason.PLAYBACK, playWatch.failed(now) || babies.values.any { it.backupWatch.failed(now) })) Diag.log("this phone cannot play")
    }

    /** For tests. */
    val plays: Boolean get() = SystemClock.elapsedRealtime() - max(playedAt, babies.values.maxOfOrNull { it.backupPlayedAt } ?: 0) < 1000

    private fun checkOutput(now: Long) {
        external = output.external()
        if (!output.muted || settings.playback == Playback.ALERTS || babies.isEmpty()) mutedSince = 0
        else if (mutedSince == 0L) mutedSince = now
        alarms.set("", AlarmReason.MUTED, mutedSince != 0L && now - mutedSince > 8_000) // not while somebody is just turning it
        // For example a schedule that begins at night.
        if (babies.isEmpty() || !Quiet.mutesUs(notifications)) disturbedSince = 0 else if (disturbedSince == 0L) disturbedSince = now
        if (alarms.set("", AlarmReason.DISTURBED, disturbedSince != 0L && now - disturbedSince > 8_000)) Diag.log("\"do not disturb\" silences this app")
        checkMoved(now)
    }

    /** A car or a speaker connects at night, and the sound of the baby goes there. */
    private fun checkMoved(now: Long) {
        val device = external
        if (device == null) {
            outputSince = 0
            if (outputGoneAt == 0L) outputGoneAt = now
            if (now - outputGoneAt > 10 * 60_000) knownOutput = null // a bad connection is not news every minute
            return
        }
        outputGoneAt = 0
        if (device == knownOutput) { outputSince = 0; return }
        if (outputSince == 0L) outputSince = now
        if (now - outputSince < 3_000) return
        knownOutput = device
        if (settings.playback != Playback.ALERTS && babies.isNotEmpty()) raise("", AlarmReason.OUTPUT, 30_000)
    }

    override fun stop(byUser: Boolean) {
        babies.values.forEach { it.close() }
        babies.clear()
        player.stop()
        ringing = emptyList()
        rtc?.dispose()
        rtc = null
    }

    override fun onPairsChanged() {
        val pairs = store.data.pairs.filter { it.role == Role.PARENT }
        babies.keys.filter { id -> pairs.none { it.id == id } }.forEach { id ->
            babies.remove(id)?.close()
            alarms.forget(id)
        }
        for (p in pairs) babies.getOrPut(p.id) { Baby(p.id).also { it.link.start(SystemClock.elapsedRealtime()) } }
        changed()
    }

    fun watchdogFired() {
        log.add(LogKind.WATCHDOG)
        raise("", AlarmReason.WATCHDOG, 60_000)
    }

    fun testAlarm(on: Boolean) {
        testUntil = if (on) SystemClock.elapsedRealtime() + 5_000 else 0
        ring(SystemClock.elapsedRealtime())
    }

    fun silence() {
        alarms.silence(SystemClock.elapsedRealtime())
        testUntil = 0
        escalation.confirm()
        ring(SystemClock.elapsedRealtime())
        changed()
    }

    private fun raise(id: String, reason: AlarmReason, forMs: Long? = null): Boolean {
        if (forMs != null) expiry[id to reason] = SystemClock.elapsedRealtime() + forMs
        return alarms.set(id, reason, true)
    }

    override fun onSignal(id: String, signal: Signal) { babies[id]?.onSignal(signal) }
    override fun onReachable(id: String) { babies[id]?.link?.onReachable(SystemClock.elapsedRealtime()) }
    override fun onNetworkChange(now: Long) = babies.values.forEach { it.link.onNetworkChange(now) }

    override fun onIceServers() = babies.values.forEach {
        it.session?.setServers(signaling.iceServers(it.id))
        it.link.onChance(SystemClock.elapsedRealtime())
    }

    override fun onSettings(settings: Settings) {
        babies.values.forEach { it.applyVolume() }
        changed()
    }

    fun setWant(id: String, want: Want) {
        store.update { s -> s.copy(pairs = s.pairs.map { if (it.id == id) it.copy(want = want) else it }) }
        babies[id]?.sendWant()
        changed()
    }

    fun talk(id: String, on: Boolean) { babies[id]?.talk(on) }

    fun sound(id: String, on: Boolean, name: String, volume: Int, minutes: Int, file: String = "", link: String = "") {
        val baby = babies[id] ?: return
        baby.soundFailed = false
        baby.session?.send(Ctl(Ctl.SOUND, on = on, name = name, volume = volume, minutes = minutes, file = file.ifEmpty { null }, link = link.ifEmpty { null }))
    }

    fun light(id: String, percent: Int, minutes: Int) { babies[id]?.session?.send(Ctl(Ctl.LIGHT, volume = percent, minutes = minutes)) }

    fun pause(id: String, on: Boolean) {
        babies[id]?.pauseAlerts(on)
        changed()
    }

    fun sendFile(id: String, uri: Uri, name: String) { babies[id]?.sendFile(uri, name) }
    fun deleteFile(id: String, file: String) { babies[id]?.session?.send(Ctl(Ctl.DELETE, file = file)) }

    /** Called from a binder thread; waits until the old surface is free. */
    fun setSurface(id: String, surface: Surface?) {
        val done = CountDownLatch(1)
        scope.launch {
            babies[id]?.setSurface(surface) { done.countDown() } ?: done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
    }

    val allConnected: Boolean get() = babies.isNotEmpty() && babies.values.all { it.link.state == ParentLink.State.CONNECTED }
    fun fault(id: String): Fault? = babies[id]?.fault
    val worst: LinkHealth get() = babies.values.maxOfOrNull { it.health } ?: LinkHealth.WAITING

    override fun tick(now: Long) {
        ticks++
        if (ticks % 4 == 0) {
            beat++
            babies.values.forEach { it.session?.send(Live(Live.HEARTBEAT, beat)); it.readStats() }
            checkOutput(now)
            val power = readPower(context)
            if (ownBattery.update(power.percent, power.charging)) {
                log.add(LogKind.PARENT_BATTERY, detail = "${power.percent}")
                alarms.set("", AlarmReason.PARENT_BATTERY, false) // ring again at the next limit
                raise("", AlarmReason.PARENT_BATTERY)
            } else if (power.charging) alarms.set("", AlarmReason.PARENT_BATTERY, false)
        }
        // An error in one place must neither stop the others nor the alarm.
        babies.values.forEach { b ->
            try {
                b.tick(now)
                b.failures = 0
            } catch (e: RuntimeException) {
                if (b.failures++ == 0) Diag.log("tick failed: ${e.stackTraceToString().take(1500)}")
                if (b.failures > 10) raise(b.id, AlarmReason.CONNECTION)
            }
        }
        try {
            checkPlayback(now)
        } catch (e: RuntimeException) {
            Diag.log("playback check failed: $e")
            raise("", AlarmReason.PLAYBACK)
        }
        expiry.entries.filter { now >= it.value }.map { it.key }.forEach { key ->
            expiry.remove(key)
            alarms.set(key.first, key.second, false)
        }
        ring(now)
        callForHelp(now)
        changed()
    }

    /** The alarm rings and nobody silences it: perhaps nobody is near this phone. */
    private fun callForHelp(now: Long) {
        val reach = settings.reach
        val open = ringing.filter { it.second.urgent || it.second == AlarmReason.NOISE }
        val round = escalation.update(now, reach.ready && open.isNotEmpty(), reach.delayMinutes * 60_000L, reach.repeatMinutes * 60_000L) ?: return
        val (id, reason) = open.first()
        val name = store.data.pairs.find { it.id == id }?.name ?: settings.deviceName
        notifier.send(reach, "schlummerfunk: $name: ${context.getString(MonitorService.alarmText(reason))}. ${context.getString(R.string.reach_nobody)}", round) { ok ->
            if (!ok) escalation.failed(SystemClock.elapsedRealtime())
        }
    }

    private fun ring(now: Long) {
        ringing = alarms.ringing(now)
        val tone = when {
            now < testUntil || ringing.any { it.second.urgent } -> AlarmPlayer.Tone.ALARM
            // Without sound from the baby a soft chime alone may not wake anybody.
            settings.playback == Playback.ALERTS && ringing.any { it.second == AlarmReason.NOISE && alarms.age(it.first, it.second, now) > INSIST_MS } -> AlarmPlayer.Tone.ALARM
            ringing.isNotEmpty() -> AlarmPlayer.Tone.CHIME
            else -> AlarmPlayer.Tone.NONE
        }
        player.play(tone, settings, gradually = now >= testUntil)
    }

    override fun fill(state: UiState) = state.copy(
        babies = babies.values.map { it.state() },
        problems = alarms.active().map { Ringing(it.first, it.second) },
        ringing = ringing.isNotEmpty(), output = external,
    )

    private companion object {
        /** Barking for ten minutes is one entry, not a hundred. */
        const val SAME_NOISE_MS = 120_000L
        const val INSIST_MS = 60_000L
        const val LONG_GAP_MS = 5 * 60_000L
        const val STALE_MS = 5_000L
        /** Reports in one message of the emergency path. */
        const val MAX_LIVE = 20
    }

    private inner class Baby(val id: String) : ParentLink.Actions, Session.Listener {
        val link = ParentLink(this)
        var session: Session? = null
        var failures = 0
        private var resetAt = 0L
        private var watch = LinkWatch(SystemClock.elapsedRealtime())
        private val battery = BatteryWatch()
        /** Opens the playback, the other one alarms. Only that one leaves out a soothing sound. */
        private val gate = NoiseGate()
        private val noise = NoiseAlert()
        private val filter = NoiseFilter()
        private var quietSince = if (resumed) pair?.quietSince ?: 0 else 0L
        private var quietStored = 0L
        private var lastNoise = 0L
        private var loudAt = -10_000L
        private val sounds = ArrayDeque<Heard>()
        private val helloSequence = SignalSequence()

        // The emergency path. It counts like the other one, but the link goes on trying to repair itself.
        private val asker = BackupAsker()
        private var backupPlayer: BackupPlayer? = null
        private var backupBeat = 0L
        private val backupSwitch = BackupSwitch(SystemClock.elapsedRealtime())
        val backupWatch = PlayWatch()
        @Volatile var backupPlayedAt = 0L
            private set
        /** Its sound is good, so WebRTC must not be heard as well, although a part of it may get through. */
        private val backupSounds get() = backupPlayer.let { it != null && SystemClock.elapsedRealtime() - it.decodedAt < 3_000 }
        /** When the baby phone has answered in any way. */
        private var signalAt = -Fault.RECENT_MS - 1
        var fault = Fault.UNKNOWN
            private set

        private var lastBeat = 0L
        private var lastSound = 0L
        private var packets = -1L
        private var level = -96f
        private var route = Route.NONE
        private var latest = Live()
        private var wasCharging: Boolean? = null
        private var micOk = true
        private var stopped = false
        private var outdated = false
        private var videoAllowed = false
        private var hasFile = false
        private var stored: List<SoundFile>? = null
        var soundFailed = false
        private var loud = false
        private var gaps = emptyList<String>()
        private var alarmAt = 0L
        private var sending: Int? = null
        private var sendingId = ""
        private val receiver = FileReceiver(blobs, { session?.send(it) }, { it.kind == FileMessage.PHOTO && it.size <= MonitorService.MAX_PHOTO }) { m ->
            if (pair?.ownProfile == false) update { it.copy(photo = m.id) }
        }

        private fun update(change: (StoredPair) -> StoredPair) = store.update { d -> d.copy(pairs = d.pairs.map { if (it.id == id) change(it) else it }) }

        /** Name and picture come from the baby phone, unless others were chosen here. */
        private fun useProfile(message: Ctl) {
            val old = pair ?: return
            if (old.ownProfile) return
            val name = message.name?.filterNot { it.isISOControl() }?.trim()?.take(40)
            update { it.copy(name = if (name.isNullOrEmpty()) it.name else name, symbol = message.symbol?.take(16) ?: "", photo = if (message.photo == null) "" else it.photo) }
            val photo = message.photo?.takeIf { it != old.photo } ?: return
            if (blobs.has(photo)) update { it.copy(photo = photo) } else session?.send(Ctl(Ctl.GET, file = photo))
        }

        fun sendFile(uri: Uri, name: String) {
            if (stored == null || sending in 0..100) return
            sending = 0
            changed()
            scope.launch {
                val blob = withContext(Dispatchers.IO) {
                    try { context.contentResolver.openInputStream(uri)?.use { blobs.add(it, MonitorService.MAX_SOUND) } }
                    catch (e: IOException) { null } catch (e: RuntimeException) { null } // not allowed any more
                }
                val s = session
                if (blob == null || s == null || !s.controlOpen) {
                    Diag.log("file not sent, readable=${blob != null}")
                    blob?.let(blobs::delete)
                    sending = -1
                    return@launch changed()
                }
                sendingId = blob
                val file = blobs.file(blob)
                s.sendFile(FileMessage(FileMessage.FILE, blob, FileMessage.SOUND, name, file.length()), file) { sending = minOf(it, 99); changed() }
            }
        }

        private fun sendingEnds(ok: Boolean) {
            if (sendingId.isEmpty()) return
            blobs.delete(sendingId)
            sendingId = ""
            sending = if (ok) null else -1
            changed()
        }

        override fun onFile(session: Session, message: FileMessage) {
            if (message.k == FileMessage.DONE) { if (message.id == sendingId) sendingEnds(message.ok) } else receiver.onMessage(message)
        }
        override fun onFileData(session: Session, data: ByteArray) = receiver.onData(data)
        var health = LinkHealth.WAITING
            private set
        private var everConnected = false
        private var talkSource: AudioSource? = null
        private var talkSince = 0L
        private var voiceLevel = -96f
        private var loudest = -96f
        private var talkTrack: AudioTrack? = null
        private val pause = AlertPause()
        private var movedAt = 0L
        private var hasLight = false
        /** When the last picture has arrived, and since when there should be some. */
        @Volatile private var frameAt = 0L
        private var pictureSince = 0L
        private var pictureAskedAt = 0L

        fun pauseAlerts(on: Boolean) {
            if (on == pause.on) return
            if (on) {
                pause.start(SystemClock.elapsedRealtime())
                expiry.remove(id to AlarmReason.NOISE)
                alarms.set(id, AlarmReason.NOISE, false)
                log.add(LogKind.PAUSED, name)
            } else {
                pause.stop()
                log.add(LogKind.PAUSE_OVER, name)
            }
        }

        /** A picture that stands still looks like a baby that sleeps well. */
        private fun checkPicture(now: Long) {
            if (pair?.want?.video != true || latest.video != true || latest.lim == 0 || health != LinkHealth.OK || asker.active) pictureSince = now
            val age = now - max(frameAt, pictureSince)
            pictureAge = if (age > STALE_MS) (age / 1000).toInt() else 0
            if (age > 2 * STALE_MS && now - pictureAskedAt > 30_000) {
                pictureAskedAt = now
                Diag.log("no picture for $age ms")
                sendWant()
            }
        }
        private var pictureAge = 0
        private var audio: AudioTrack? = null
        private var video: VideoTrack? = null
        private var surface: Surface? = null
        private var renderer: EglRenderer? = null
        private var videoWidth = 0
        private var videoHeight = 0

        private val pair get() = store.data.pairs.find { it.id == id }
        private val name get() = pair?.name.orEmpty()

        private val sink = VideoSink { frame ->
            renderer?.onFrame(frame)
            frameAt = SystemClock.elapsedRealtime()
            if (frame.rotatedWidth != videoWidth || frame.rotatedHeight != videoHeight) {
                videoWidth = frame.rotatedWidth
                videoHeight = frame.rotatedHeight
                changed()
            }
        }

        // ParentLink.Actions

        override fun reset(sid: String) {
            closeSession()
            resetAt = SystemClock.elapsedRealtime()
            val r = rtc ?: return
            session = Session(scope, r, Role.PARENT, sid, settings.deviceName, signaling.iceServers(id), this)
        }

        override fun sendHello(sid: String) {
            signaling.send(id, helloSequence.number(Signal(Signal.HELLO, PROTOCOL_VERSION, PROTOCOL_MIN_VERSION, sid, name = settings.deviceName))
                .let { it.copy(n = it.n + 1_000_000) }) // the session numbers its own signals from 1
        }

        override fun sendRestart() {
            Diag.log("asking for repair")
            session?.askForRepair()
        }

        /** See [BackupSwitch]. */
        private fun checkBackup(now: Long, heard: Long) {
            val needed = backupSwitch.needed(now, heard) && !stopped
            if (needed != asker.active) {
                Diag.log("emergency path ${if (needed) "on" else "off"}")
                signaling.setUrgent(id, needed)
                if (needed) asker.start(now) else {
                    endBackup()
                    applyVolume()
                }
                changed()
            }
            asker.tick(now)?.let { signaling.send(id, it) }
            if (needed) applyVolume()
        }

        fun checkBackupPlayback(now: Long) {
            if (!backupWatch.restart(now, asker.active && backupPlayer != null && health == LinkHealth.OK, backupPlayedAt)) return
            Diag.log("the emergency path is not played, starting it again")
            backupPlayer?.stop()
            backupPlayer = null // the next message makes a new one
        }

        private fun endBackup() {
            asker.stop()
            backupPlayer?.stop()
            backupPlayer = null
            backupBeat = 0
        }

        private fun onBackup(signal: Signal) {
            val now = SystemClock.elapsedRealtime()
            if (!signal.compatible || !asker.accepts(now, signal)) return
            signalAt = now
            val all = signal.live.orEmpty().take(MAX_LIVE)
            val packets = (signal.opus ?: signal.adpcm)?.let(OpusPackets::decode).orEmpty()
            if (packets.isNotEmpty() && backupPlayer == null) backupPlayer = BackupPlayer { backupPlayedAt = SystemClock.elapsedRealtime() }
            all.filter { it.k == Live.HEARTBEAT }.forEach { backupBeat = now; onLive(it, now) }
            val levels = all.filter { it.k == Live.LEVEL }
            asker.levelTimes(now, levels.size).zip(levels) { at, l -> onLive(l, at) }
            applyVolume()
            backupPlayer?.add(packets, adpcm = signal.opus == null)
        }

        fun onSignal(signal: Signal) {
            if (signal.k == Signal.SOUND) return onBackup(signal)
            val s = session ?: return
            if (signal.to != s.sid) return
            signalAt = SystemClock.elapsedRealtime()
            when (signal.k) {
                Signal.BYE -> {
                    Diag.log("session ended by the baby phone, ${signal.why?.take(20)}")
                    if (signal.why == Signal.BY_USER) {
                        stopped = true
                        alarms.forget(id) // for example "not charging": it was unplugged first
                    }
                    link.onBye(SystemClock.elapsedRealtime())
                }
                Signal.OFFER -> {
                    if (!signal.compatible || signal.sdp == null) { outdated = true; return }
                    outdated = false
                    if (stopped) { // it has been started again and gets the same time to connect as at the beginning
                        stopped = false
                        watch = LinkWatch(SystemClock.elapsedRealtime())
                    }
                    if (link.onOffer(SystemClock.elapsedRealtime(), signal.to)) s.onSignal(signal)
                }
                else -> if (signal.sid == s.peerSid || s.peerSid == null) s.onSignal(signal)
            }
        }

        fun tick(now: Long) {
            // If the user interface dies while the button is held, nobody sends the end.
            if (talkTrack != null && now - talkSince > 60_000) talk(false)
            // While the baby phone itself reports a dead microphone, missing sound is not the network's fault.
            val heard = if (micOk && lastBeat > 0) minOf(lastBeat, lastSound) else lastBeat
            val alive = heard > 0 && now - heard < ParentLink.ALIVE_MS
            checkBackup(now, heard)
            // Sound counts once it is unpacked, so that a message without any does not look like a quiet baby.
            val backup = if (micOk && backupBeat > 0) minOf(backupBeat, backupPlayer?.decodedAt ?: 0) else backupBeat
            val last = maxOf(heard, backup)
            if (last > 0) watch.alive(maxOf(last, watchedUntil)).also { watchedUntil = maxOf(last, watchedUntil) }
            link.calm = asker.active && backup > 0 && now - backup < ParentLink.ALIVE_MS
            if (session == null && now - resetAt > 5_000) link.start(now) // it could not be created
            else link.tick(now, alive)
            val old = health
            health = watch.health(now, settings.warnSeconds * 1000L, settings.alarmSeconds * 1000L)
            fault = if (health == LinkHealth.OK || stopped) Fault.UNKNOWN
                else Fault.of(online(), signaling.serverAnswers(id), now - signalAt <= Fault.RECENT_MS)
            if (health != old) {
                Diag.log("connection $old -> $health, ${(now - watchedUntil) / 1000} s, link ${link.state}, route $shownRoute, fault $fault")
                if (health == LinkHealth.LOST) lostAt = now
                if (health == LinkHealth.LOST) log.add(LogKind.LOST, name)
                if (health == LinkHealth.OK) {
                    // Nobody knows what happened during a long interruption.
                    if (quietSince == 0L || now - lostAt > LONG_GAP_MS && old == LinkHealth.LOST) awake()
                    log.add(if (old == LinkHealth.LOST || (everConnected && old == LinkHealth.WAITING)) LogKind.RESTORED else LogKind.CONNECTED, name,
                        shownRoute.name)
                    everConnected = true
                }
            }
            val lost = health == LinkHealth.LOST && !stopped
            alarms.set(id, AlarmReason.STOPPED, stopped)
            alarms.set(id, AlarmReason.CONNECTION, lost && (everConnected || resumed))
            alarms.set(id, AlarmReason.NOT_CONNECTED, lost && !everConnected && !resumed)
            checkPicture(now)
            if (pause.update(now, noise.active)) log.add(LogKind.PAUSE_OVER, name)
            if (talkTrack != null) voiceLevel = voice.takeLevel().also { loudest = maxOf(loudest, it) }
            if (health != LinkHealth.OK && level > -96f) { level = -96f; applyVolume() }
        }

        private var watchedUntil = 0L
        private val shownRoute get() = if (asker.active && backupBeat > 0) Route.BACKUP else route
        private var lostAt = 0L

        fun readStats() {
            val s = session ?: return
            s.stats { stats ->
                if (s !== session) return@stats
                if (stats.audioPackets > packets) {
                    packets = stats.audioPackets
                    if (packets > 0) lastSound = SystemClock.elapsedRealtime()
                }
                if (stats.route != route) {
                    route = stats.route
                    Diag.log("route $route, ${stats.rttMs} ms")
                }
                if (beat % 150 == 0) Diag.log("route $route, ${stats.rttMs} ms, ${stats.audioPackets} packets, ${stats.lost} lost")
            }
        }

        // Session.Listener

        override fun send(session: Session, signal: Signal) = signaling.send(id, signal)

        override fun onLive(session: Session, message: Live) {
            if (session !== this.session) return
            val now = SystemClock.elapsedRealtime()
            if (message.k == Live.HEARTBEAT) lastBeat = now
            // Twice the same noise would look like two.
            if (message.k != Live.LEVEL || !asker.active || now - backupBeat > 3_000) onLive(message, now)
        }

        /** Over whatever path. */
        private fun onLive(message: Live, now: Long) {
            when (message.k) {
                Live.LEVEL -> {
                    level = message.db ?: return
                    val open = gate.open
                    val threshold = NoiseGate.threshold(settings.sensitivity)
                    val loud = level >= threshold
                    val verdict = message.snd?.let { Verdict(SoundKind.of(it) ?: SoundKind.UNKNOWN, message.oth == true) }
                    val counts = if (settings.filterOthers) filter.counts(now, loud, verdict) else loud
                    if (loud) loudAt = now
                    // A bark is over before it is recognised.
                    if (verdict != null && now - loudAt < 1500) heard(verdict.kind, settings.filterOthers && verdict.other && !(loud && counts))
                    if (counts) lastNoise = System.currentTimeMillis()
                    gate.onLevel(now, if (counts) maxOf(level, threshold) else -96f, threshold)
                    if (noise.onLevel(now, level, threshold, message.flr, counts, late = settings.filterOthers,
                            baby = verdict?.kind?.human == true, patient = settings.quietLater)) log.add(LogKind.NOISE, name)
                    if (noise.active) {
                        if (counts) awake()
                        // Again and again, so that it rings as long as the baby cries.
                        if (!pause.on && (settings.noiseAlert || settings.playback == Playback.ALERTS)) raise(id, AlarmReason.NOISE, 30_000)
                    }
                    if (open != gate.open) applyVolume()
                    changed()
                }
                Live.HEARTBEAT -> {
                    latest = message
                    val ok = message.mic == null || message.mic == "ok"
                    if (ok != micOk) {
                        micOk = ok
                        if (!ok) log.add(LogKind.MIC_FAILED, name, message.mic.orEmpty())
                    }
                    alarms.set(id, AlarmReason.MICROPHONE, !ok)
                    if (battery.update(message.bat, message.chg)) {
                        log.add(LogKind.BABY_BATTERY, name, "${message.bat}")
                        alarms.set(id, AlarmReason.BABY_BATTERY, false)
                        raise(id, AlarmReason.BABY_BATTERY)
                    } else if (message.chg == true) alarms.set(id, AlarmReason.BABY_BATTERY, false)
                    if (wasCharging == true && message.chg == false) {
                        log.add(LogKind.UNPLUGGED, name)
                        raise(id, AlarmReason.BABY_UNPLUGGED)
                    } else if (message.chg == true) alarms.set(id, AlarmReason.BABY_UNPLUGGED, false)
                    message.chg?.let { wasCharging = it }
                    if (alarms.set(id, AlarmReason.BABY_HOT, message.hot == true)) log.add(LogKind.HOT, name)
                }
            }
        }

        /** Remembers what was heard, so that the parents can see in the morning what may have woken the baby. */
        private fun heard(kind: SoundKind, filtered: Boolean) {
            val now = System.currentTimeMillis()
            val i = sounds.indexOfLast { it.kind == kind.id && it.filtered == filtered && now - it.to < SAME_NOISE_MS }
            if (i >= 0) {
                val same = sounds.removeAt(i)
                sounds.addLast(same.copy(to = now))
                return
            }
            sounds.addLast(Heard(now, now, kind.id, filtered))
            if (sounds.size > 12) sounds.removeFirst()
            if (kind != SoundKind.UNKNOWN) log.add(LogKind.SOUND, name, kind.id + if (filtered) " filtered" else "")
        }

        /** The baby makes more than a single sound: the quiet time starts again. */
        private fun awake() {
            quietSince = System.currentTimeMillis()
            if (quietSince - quietStored < 60_000) return
            quietStored = quietSince
            store.update { d -> d.copy(pairs = d.pairs.map { if (it.id == id) it.copy(quietSince = quietSince) else it }) }
        }

        override fun onCtl(session: Session, message: Ctl) {
            when (message.k) {
                Ctl.CAPS -> {
                    videoAllowed = message.videoAllowed == true
                    hasFile = message.hasFile == true
                    loud = message.loud == true
                    gaps = message.gaps.orEmpty().filter { it in Ctl.GAPS }.distinct()
                    alarmAt = message.alarmAt ?: 0
                    hasLight = message.light == true
                    stored = message.files?.filter { Blobs.isId(it.id) }
                    message.relayKey?.let(::useRelayKey)
                    useProfile(message)
                }
                Ctl.EVENT -> when (message.name) {
                    "motion" -> {
                        log.add(LogKind.MOTION, name)
                        movedAt = System.currentTimeMillis()
                        raise(id, AlarmReason.MOTION, 30_000)
                    }
                    "soundFailed" -> { soundFailed = true; log.add(LogKind.SOUND_FAILED, name) }
                    "videoOff" -> log.add(LogKind.VIDEO_OFF, name)
                }
            }
            changed()
        }

        /** The baby phone passes on a key that works. An own one that works as well stays. */
        private fun useRelayKey(key: String) {
            if (key.length !in 16..300 || key == pair?.relayKey || signaling.keyAccepted(id)) return
            store.update { d -> d.copy(pairs = d.pairs.map { if (it.id == id) it.copy(relayKey = key) else it }) }
            signaling.setRelayKey(id, key)
        }

        override fun onControlOpen(session: Session) = sendWant()

        fun sendWant() {
            // Watching is not remembered: after an interruption of the app the camera stays off.
            session?.send(Ctl(Ctl.WANT, want = pair?.want ?: return))
        }

        override fun onTracks(session: Session, audio: AudioTrack?, video: VideoTrack?) {
            if (session !== this.session) return
            this.audio = audio
            applyVolume()
            if (this.video !== video) {
                this.video = video
                video?.addSink(sink)
            }
        }

        override fun onState(session: Session, connected: Boolean, failed: Boolean) {
            if (session === this.session && failed) link.onFailed(SystemClock.elapsedRealtime())
        }

        fun applyVolume() {
            val on = talkTrack == null && when (settings.playback) {
                Playback.CONTINUOUS -> true
                Playback.NOISE -> gate.open
                Playback.ALERTS -> false
            }
            val gain = if (on) settings.gainPercent.coerceIn(0, 800) / 100.0 else 0.0
            audio?.setVolume(if (backupSounds) 0.0 else gain)
            backupPlayer?.gain = gain.toFloat()
        }

        fun talk(on: Boolean) {
            val s = session
            if (on == (talkTrack != null) || (on && s?.connected != true)) return
            if (on) {
                val source = rtc!!.factory.createAudioSource(MediaConstraints())
                val track = rtc!!.factory.createAudioTrack("talk", source)
                talkSource = source
                talkTrack = track
                talkSince = SystemClock.elapsedRealtime()
                voice.reset()
                voiceLevel = -96f
                loudest = -96f
                rtc!!.setMicrophone(true)
                s!!.send(Ctl(Ctl.TALK, on = true))
                s.setTalk(track)
            } else endTalk()
            applyVolume() // half duplex: no echo and no feedback
            changed()
        }

        private fun endTalk() {
            if (talkTrack == null) return
            session?.send(Ctl(Ctl.TALK, on = false))
            session?.setTalk(null)
            rtc?.setMicrophone(false)
            Diag.log("talked for ${SystemClock.elapsedRealtime() - talkSince} ms, loudest $loudest dB")
            talkTrack?.dispose(); talkTrack = null
            talkSource?.dispose(); talkSource = null
        }

        fun setSurface(new: Surface?, done: () -> Unit) {
            val r = renderer
            if (new != null) {
                val fresh = r ?: EglRenderer("baby").also {
                    it.init(rtc!!.egl.eglBaseContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
                    renderer = it
                }
                if (surface != null) fresh.releaseEglSurface { }
                surface = new
                fresh.createEglSurface(new)
                done()
            } else if (r != null && surface != null) {
                surface = null
                r.releaseEglSurface(done)
            } else done()
        }

        fun beforeRebuild() {
            closeSession()
            endBackup() // the next tick starts it again
            renderer?.release()
            renderer = null
        }

        fun afterRebuild(now: Long) {
            link.start(now)
            surface?.let { s -> surface = null; if (s.isValid) setSurface(s) { } }
        }

        private fun closeSession() {
            endTalk()
            video?.removeSink(sink)
            video = null
            audio = null
            packets = -1
            lastBeat = 0
            lastSound = 0
            route = Route.NONE
            session?.close()
            session = null
            receiver.close()
            sendingEnds(false)
        }

        fun close() {
            link.stop()
            endBackup()
            closeSession()
            renderer?.release()
            renderer = null
        }

        fun state(): BabyState {
            val now = SystemClock.elapsedRealtime()
            // In whole seconds, so that the state does not change all the time.
            fun clock(left: Long?) = if (left == null) 0 else (System.currentTimeMillis() + left) / 1000 * 1000
            val left = pause.left(now)
            return BabyState(id, name, health, if (watchedUntil > 0) ((now - watchedUntil) / 1000).toInt() else 0, fault, shownRoute,
                if (talkTrack != null) voiceLevel else level, talkTrack == null && gate.open, quietSince, lastNoise, sounds.toList(),
                latest.bat, latest.chg, micOk, stopped, outdated, videoAllowed, latest.video == true, videoWidth, videoHeight, latest.lim,
                latest.sound == true, hasFile, stored, soundFailed, sending, pair?.symbol.orEmpty(), pair?.photo.orEmpty(), loud, gaps, alarmAt, talkTrack != null, pictureAge,
                clock(left?.first), clock(left?.second), (latest.lit ?: 0).takeIf { hasLight }, latest.vis == false, noise.active, movedAt)
        }
    }
}
