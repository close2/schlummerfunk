package monster.hexe.schlummerfunk

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.PairingPhase
import monster.hexe.schlummerfunk.common.Route
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.connection.LanAddress
import monster.hexe.schlummerfunk.connection.Rtc
import monster.hexe.schlummerfunk.monitor.BabyMonitor
import monster.hexe.schlummerfunk.monitor.EventLog
import monster.hexe.schlummerfunk.monitor.Monitor
import monster.hexe.schlummerfunk.monitor.MonitorService
import monster.hexe.schlummerfunk.monitor.Networks
import monster.hexe.schlummerfunk.monitor.Pairing
import monster.hexe.schlummerfunk.monitor.ParentMonitor
import monster.hexe.schlummerfunk.monitor.SoundRecognizer
import monster.hexe.schlummerfunk.monitor.Store
import monster.hexe.schlummerfunk.monitor.Stored
import monster.hexe.schlummerfunk.monitor.StoredPair
import monster.hexe.schlummerfunk.protocol.AlarmReason
import monster.hexe.schlummerfunk.protocol.Crypto
import monster.hexe.schlummerfunk.protocol.Invite
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.PairKeys
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.Signal
import monster.hexe.schlummerfunk.protocol.Signaling
import monster.hexe.schlummerfunk.protocol.Want
import monster.hexe.schlummerfunk.protocol.parseHostPort
import monster.hexe.schlummerfunk.protocol.toBase64
import monster.hexe.schlummerfunk.ui.Client
import monster.hexe.schlummerfunk.ui.MainActivity
import kotlin.random.Random
import monster.hexe.schlummerfunk.common.Channel
import monster.hexe.schlummerfunk.common.Contact
import monster.hexe.schlummerfunk.common.Reach
import monster.hexe.schlummerfunk.common.Settings
import monster.hexe.schlummerfunk.monitor.Notifier
import monster.hexe.schlummerfunk.protocol.Telegram
import monster.hexe.schlummerfunk.protocol.WhatsApp
import monster.hexe.schlummerfunk.protocol.Blobs
import kotlin.math.roundToInt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Two "phones" on one device: real WebRTC, sockets, microphone and camera; nothing is mocked. */
@RunWith(AndroidJUnit4::class)
class EndToEndTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val phones = mutableListOf<Phone>()
    private lateinit var client: Client

    /** The other phone, without service and user interface. */
    private inner class Phone(val role: Role, val name: String) : Signaling.Listener {
        val thread = HandlerThread(name).apply { start() }
        val scope = CoroutineScope(Handler(thread.looper).asCoroutineDispatcher())
        val store = on { Store(context, "$name.bin").apply { update { Stored(role = role, settings = Settings(deviceName = name, server = "", warnSeconds = 5, alarmSeconds = 15)) } } }
        val signaling = on { Signaling(scope, role, this@Phone) }
        var monitor: Monitor? = null
        var pairing: Pairing? = null

        init {
            phones += this
            scope.launch {
                var n = 0
                while (true) {
                    delay(250)
                    (monitor as? BabyMonitor)?.sendLevel()
                    if (++n % 2 == 0) { monitor?.tick(SystemClock.elapsedRealtime()); pairing?.tick() }
                    if (n % 8 == 0) signaling.connectLan()
                }
            }
        }

        fun <T> on(block: () -> T): T = if (Thread.currentThread() === thread) block() else runBlocking { withContext(scope.coroutineContext) { block() } }
        fun state(): UiState = on { monitor!!.fill(UiState()) }
        val log = EventLog(context)

        val blobs = Blobs(File(context.filesDir, "blobs-$name").apply { deleteRecursively() })
        val notifier = Notifier(context, scope, log)

        /** Monitoring starts, with or without another phone. */
        fun watch() = on {
            val m = if (role == Role.BABY) BabyMonitor(context, scope, store, signaling, Networks(context, scope) {}, log, blobs, notifier) {}
                else ParentMonitor(context, scope, store, signaling, log, blobs, notifier) {}
            monitor = m
            m.start()
        }

        fun set(change: (Settings) -> Settings) = on { store.update { it.copy(settings = change(it.settings)) }; monitor?.onSettings(store.data.settings) }

        fun start(pair: StoredPair) = on {
            store.update { it.copy(pairs = listOf(pair)) }
            watch()
            signaling.add(pair.id, PairKeys(java.util.Base64.getDecoder().decode(pair.key)), pair.server, pair.relayKey.ifEmpty { null }, pair.lan.mapNotNull(::parseHostPort))
        }

        fun stop(byUser: Boolean = false) = on { monitor?.stop(byUser); monitor = null }
        override fun onSignal(id: String, signal: Signal) { if (id == Pairing.ID) pairing?.onSignal(signal) else monitor?.onSignal(id, signal) }
        override fun onReachable(id: String) { if (id == Pairing.ID) pairing?.onReachable() else monitor?.onReachable(id) }
        override fun onStateChanged() { monitor?.onIceServers() }

        /** As if the key had been entered in the settings of this phone. */
        fun enterKey(key: String) = on {
            store.update { d -> d.copy(pairs = d.pairs.map { it.copy(relayKey = key) }) }
            store.data.pairs.forEach { signaling.setRelayKey(it.id, key) }
        }
        override fun onServerError(url: String, code: String, id: String?) {}
    }

    private fun eventually(what: String, seconds: Int = 30, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + seconds * 1000
        while (!check()) {
            if (SystemClock.elapsedRealtime() > end) {
                screenshot("failed")
                throw AssertionError("timeout: $what; service: ${client.state.value}; others: ${phones.filter { it.monitor != null }.map { it.state() }}")
            }
            Thread.sleep(100)
        }
    }

    private fun screenshot(name: String) {
        Thread.sleep(700)
        val dir = File(context.getExternalFilesDir(null), "screenshots").apply { mkdirs() }
        instrumentation.uiAutomation.takeScreenshot()?.let { b -> File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) } }
    }

    private fun tap(text: Int) = tap(context.getString(text))

    private fun tap(label: String) {
        // A card's title can have the same text as its button; the button comes last.
        repeat(8) { attempt ->
            var found = device.wait(Until.findObjects(By.text(label)), 5_000)?.lastOrNull()
            val x = device.displayWidth / 2; val h = device.displayHeight
            for (down in listOf(true, true, false, false, false)) if (found == null) { // further down or up on the page
                device.swipe(x, if (down) h * 3 / 4 else h / 4, x, if (down) h / 4 else h * 3 / 4, 40)
                found = device.wait(Until.findObjects(By.text(label)), 2_000)?.lastOrNull()
            }
            assertNotNull("no \"$label\" on the screen", found)
            try {
                return found!!.click()
            } catch (e: StaleObjectException) { // the screen has just changed
                if (attempt == 7) throw e
                Thread.sleep(300)
            }
        }
    }

    @Before fun setUp() {
        for (p in listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS)) try {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, p)
        } catch (_: SecurityException) { } // does not exist in older versions
        // A quiet room, about -66 dB. The microphone of an emulator sometimes delivers only zeros, which is a reason to ring.
        Rtc.babyVoice = { buffer -> for (i in 0 until buffer.capacity() / 2) { val s = Random.nextInt(-28, 29); buffer.put(2 * i, s.toByte()); buffer.put(2 * i + 1, (s shr 8).toByte()) } }
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
        client = Client(context)
        instrumentation.runOnMainSync { client.bind() }
        eventually("service answers") { client.state.value.loaded }
        client.state.value.pairs.forEach { client.send(Command.RemovePair(it.id)) }
        client.send(Command.SetRole(null))
        client.send(Command.Save(client.state.value.settings.copy(server = "", relayKey = "", checkUpdates = false, nightScreen = false, warnSeconds = 5, alarmSeconds = 15)))
        eventually("clean") { client.state.value.run { pairs.isEmpty() && role == null && settings.alarmSeconds == 15 } }
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    @After fun tearDown() {
        Rtc.parentVoice = null
        Rtc.babyVoice = null
        Rtc.onlyRelay = false
        Rtc.videoLimit = null
        client.send(Command.Stop)
        eventually("service stops") { !client.state.value.running }
        phones.forEach { it.stop(); it.on { it.signaling.close() }; it.scope.cancel(); it.thread.quitSafely() }
        instrumentation.runOnMainSync { client.unbind() }
    }

    @Test fun connectionVideoAlarmAndRecovery() {
        MonitorService.cameraReady = true
        val baby = Phone(Role.BABY, "baby")
        val parent = Phone(Role.PARENT, "parent")
        val port = baby.on { baby.signaling.listen(0) }
        val key = Crypto.randomBytes(32).toBase64()
        val babyPair = StoredPair("p", "Parent", Role.BABY, key, "")
        val parentPair = StoredPair("p", "Baby", Role.PARENT, key, "", lan = listOf("127.0.0.1:$port"))
        baby.start(babyPair)
        parent.start(parentPair)
        fun seen() = parent.state().babies.single()
        eventually("connected") { seen().health == LinkHealth.OK }
        eventually("route") { seen().route == Route.LOCAL }
        eventually("listener is shown on the baby phone") { baby.state().listeners.singleOrNull()?.name == "Parent" }
        eventually("battery is reported") { seen().battery != null }
        assertTrue("quiet time runs", seen().quietSince > 0)

        eventually("video allowed") { seen().videoAllowed }
        parent.on { (parent.monitor as ParentMonitor).setWant("p", Want(video = true, boost = true)) }
        eventually("picture arrives") { seen().videoWidth > 0 }
        assertTrue(baby.state().cameraOn)
        parent.on { (parent.monitor as ParentMonitor).setWant("p", Want()) }
        eventually("camera goes off") { !baby.state().cameraOn }

        // The parent speaks: a tone instead of the emulator's silent microphone must come out of the baby phone.
        val audio = context.getSystemService(AudioManager::class.java)
        fun heard() = baby.on { (baby.monitor as BabyMonitor).playedLevel }
        Rtc.parentVoice = { buffer ->
            for (i in 0 until buffer.capacity() / 2) { // little endian, period of 16 samples
                buffer.put(2 * i, 0)
                buffer.put(2 * i + 1, if (i % 16 < 8) 0x20 else 0xE0.toByte())
            }
        }
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        // While the button is not pressed, the closed microphone must cost next to nothing.
        val cpu = android.os.Process.getElapsedCpuTime()
        Thread.sleep(3000)
        android.util.Log.i("schlummerfunk", "TEST ${android.os.Process.getElapsedCpuTime() - cpu} ms processor time in 3 s")
        // Android 10 counts two recorders of one app as one.
        fun recorders(n: Int) = android.os.Build.VERSION.SDK_INT < 31 || audio.activeRecordingConfigurations.size == n
        assertTrue("only the baby phone records", recorders(1))
        repeat(8) { assertTrue("the parent is heard without the button", heard() < -60); Thread.sleep(250) }
        repeat(2) {
            parent.on { (parent.monitor as ParentMonitor).talk("p", true) }
            eventually("baby phone plays the parent") { baby.state().listeners.single().talking }
            eventually("microphone of the parent phone is on") { recorders(2) }
            eventually("the voice arrives", 10) { heard() > -40 }
            eventually("own voice is shown", 5) { seen().level > -40 }
            assertTrue("volume of the baby phone", audio.getStreamVolume(AudioManager.STREAM_MUSIC) > 0)
            parent.on { (parent.monitor as ParentMonitor).talk("p", false) }
            eventually("talking ends") { !baby.state().listeners.single().talking }
            eventually("microphone is off again") { recorders(1) }
            eventually("silence") { heard() < -60 }
            eventually("old volume") { audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 }
        }

        // The volume is at zero now, and the parents must learn about it.
        eventually("muted") { parent.state().problems.any { it.reason == AlarmReason.MUTED } }
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        eventually("not muted any more") { parent.state().problems.isEmpty() }

        // The media volume of the baby phone is often at zero. The rain must be heard nevertheless.
        fun sound(on: Boolean, name: String, volume: Int = 40, file: String = "", link: String = "") =
            parent.on { (parent.monitor as ParentMonitor).sound("p", on, name, volume, 0, file, link) }
        fun soothes() = baby.on { (baby.monitor as BabyMonitor).soothes }
        fun media() = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val loudest = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        for (name in listOf("white", "pink", "brown")) {
            sound(true, name)
            eventually("$name plays") { soothes() && seen().soundOn && media() == (loudest * 0.4f).roundToInt() }
        }
        sound(true, "brown", 80)
        eventually("louder") { media() == (loudest * 0.8f).roundToInt() }
        sound(false, "brown")
        eventually("silent again, with the old volume") { !soothes() && !seen().soundOn && media() == 0 }
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)

        // A file of the parents.
        val wav = File(context.cacheDir, "Song.wav").apply { writeBytes(wav(30)) }
        parent.on { (parent.monitor as ParentMonitor).sendFile("p", android.net.Uri.fromFile(wav), wav.name) }
        eventually("file arrives") { seen().files?.singleOrNull()?.name == "Song" && seen().sending == null }
        val song = seen().files!!.single().id
        assertTrue("content", baby.blobs.file(song).readBytes().contentEquals(wav.readBytes()))
        sound(true, "file", file = song)
        eventually("file plays") { soothes() }
        sound(false, "file")
        eventually("file stops") { !soothes() }

        // Another app with music, here a player of this test.
        val other = android.media.MediaPlayer().apply { setDataSource(wav.path); isLooping = true; prepare() }
        val session = android.media.session.MediaSession(context, "other")
        try {
            instrumentation.runOnMainSync {
                session.setCallback(object : android.media.session.MediaSession.Callback() {
                    override fun onPlay() { other.start() }
                    override fun onPause() { other.pause() }
                })
                session.setPlaybackState(android.media.session.PlaybackState.Builder().setState(android.media.session.PlaybackState.STATE_PAUSED, 0, 1f)
                    .setActions(android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE).build())
                session.isActive = true
            }
            sound(true, "app")
            eventually("the other app plays") { other.isPlaying }
            Thread.sleep(8000)
            assertTrue("and is noticed", seen().soundOn && !seen().soundFailed)
            parent.on { (parent.monitor as ParentMonitor).talk("p", true) }
            eventually("it pauses while a parent speaks") { !other.isPlaying }
            parent.on { (parent.monitor as ParentMonitor).talk("p", false) }
            eventually("and goes on") { other.isPlaying }
            sound(false, "app")
            eventually("the other app stops") { !other.isPlaying }
            instrumentation.runOnMainSync { session.isActive = false }
        } finally { session.release(); other.release() }
        sound(true, "link", link = "file:///sdcard/x")
        eventually("only web links") { seen().soundFailed }
        parent.on { (parent.monitor as ParentMonitor).deleteFile("p", song) }
        eventually("file is gone") { seen().files!!.isEmpty() && !baby.blobs.has(song) }

        // Name and picture.
        val photo = baby.blobs.add(ByteArray(20_000) { it.toByte() }.inputStream(), 300_000)!!
        baby.set { it.copy(babyName = "Mia", babySymbol = "🦊", babyPhoto = photo) }
        eventually("name and picture") { seen().run { name == "Mia" && symbol == "🦊" && this.photo == photo } && parent.blobs.has(photo) }

        sound(true, "pink", 10)
        eventually("sound plays") { baby.state().soundOn }

        baby.stop()
        val lost = SystemClock.elapsedRealtime()
        eventually("alarm") { parent.state().run { ringing && problems.any { it.reason == AlarmReason.CONNECTION } } }
        val took = SystemClock.elapsedRealtime() - lost
        assertTrue("alarm after $took ms", took in 11_000..20_000)
        baby.start(babyPair)
        eventually("recovers by itself") { parent.state().run { !ringing || problems.none { it.reason == AlarmReason.CONNECTION } } && seen().health == LinkHealth.OK }

        // Stopped on purpose: a short gentle hint, never the alarm.
        baby.stop(byUser = true)
        eventually("hint", 5) { parent.state().run { ringing && problems.single().reason == AlarmReason.STOPPED } }
        val end = SystemClock.elapsedRealtime() + 25_000
        while (SystemClock.elapsedRealtime() < end) {
            assertTrue("alarm after a normal stop", parent.state().problems.none { it.reason.urgent })
            Thread.sleep(250)
        }
        assertFalse("becomes quiet by itself", parent.state().ringing)
        baby.start(babyPair)
        eventually("works again after a new start") { parent.state().problems.isEmpty() && seen().health == LinkHealth.OK }
    }

    private val relayKey: String get() = InstrumentationRegistry.getArguments().getString("relayKey").orEmpty()

    /** A real server with a relay, see emulator-test.sh. */
    private fun relayServer(): String {
        val url = InstrumentationRegistry.getArguments().getString("server").orEmpty()
        assumeTrue("no server", url.isNotEmpty())
        return url
    }

    /** Two phones that cannot reach each other at all, until the key for the relay is entered. */
    @Test fun relayCarriesSoundAndVideo() {
        val server = relayServer()
        Rtc.onlyRelay = true
        MonitorService.cameraReady = true
        val baby = Phone(Role.BABY, "baby")
        val parent = Phone(Role.PARENT, "parent")
        val key = Crypto.randomBytes(32).toBase64()
        baby.start(StoredPair("p", "Parent", Role.BABY, key, server))
        parent.start(StoredPair("p", "Baby", Role.PARENT, key, server))
        fun seen() = parent.state().babies.single()
        fun tone(buffer: java.nio.ByteBuffer) {
            for (i in 0 until buffer.capacity() / 2) { buffer.put(2 * i, 0); buffer.put(2 * i + 1, if (i % 16 < 8) 0x20 else 0xE0.toByte()) }
        }
        eventually("server") { listOf(baby, parent).all { p -> p.on { p.signaling.relayOffered("p") == false } } }

        // Until then the sound comes through the server itself.
        eventually("emergency path") { seen().health == LinkHealth.OK && seen().route == Route.BACKUP }
        eventually("the baby phone shows who listens") { baby.state().listeners.singleOrNull()?.route == Route.BACKUP }
        assertTrue("quiet room: ${seen().level}", seen().level < -40)
        val quiet = Rtc.babyVoice
        Rtc.babyVoice = ::tone
        eventually("the baby is heard on the emergency path", 10) { seen().level > -40 }
        Rtc.babyVoice = quiet
        val end = SystemClock.elapsedRealtime() + 40_000 // longer than several attempts of WebRTC
        while (SystemClock.elapsedRealtime() < end) {
            assertTrue("the emergency path holds: ${seen()}", seen().health == LinkHealth.OK && seen().route == Route.BACKUP && seen().micOk)
            assertTrue("no alarm: ${parent.state().problems}", parent.state().problems.none { it.reason.urgent })
            assertTrue("this phone plays", parent.on { (parent.monitor as ParentMonitor).plays })
            Thread.sleep(250)
        }

        baby.enterKey(relayKey)
        parent.enterKey(relayKey)
        val start = SystemClock.elapsedRealtime()
        eventually("connected through the relay") { seen().health == LinkHealth.OK && seen().route != Route.BACKUP }
        android.util.Log.i("schlummerfunk", "TEST relay works after ${SystemClock.elapsedRealtime() - start} ms")
        eventually("route") { seen().route == Route.RELAY }

        // From the baby: health needs its sound. A loud baby must be loud here.
        assertTrue("quiet room: ${seen().level}", seen().level < -40)
        val room = Rtc.babyVoice
        Rtc.babyVoice = ::tone
        eventually("the baby is heard", 10) { seen().level > -40 }
        Rtc.babyVoice = room

        // To the baby.
        fun heard() = baby.on { (baby.monitor as BabyMonitor).playedLevel }
        Rtc.parentVoice = ::tone
        parent.on { (parent.monitor as ParentMonitor).talk("p", true) }
        eventually("the voice arrives", 10) { heard() > -40 }
        parent.on { (parent.monitor as ParentMonitor).talk("p", false) }
        eventually("silence") { heard() < -60 }

        eventually("video allowed") { seen().videoAllowed }
        parent.on { (parent.monitor as ParentMonitor).setWant("p", Want(video = true)) }
        eventually("picture arrives") { seen().videoWidth > 0 }

        // The relay is busy: a smaller picture, then none, then all again.
        // WebRTC makes it a third smaller while the emulator is busy: 640 instead of 960 or 1024. Half of it is at most 512.
        eventually("large picture") { maxOf(seen().videoWidth, seen().videoHeight) > 600 }
        Rtc.videoLimit = 300
        eventually("small picture") { seen().videoLimit == 300 && seen().videoOn && maxOf(seen().videoWidth, seen().videoHeight) in 1..600 }
        Rtc.videoLimit = 0
        eventually("no picture") { seen().videoLimit == 0 && !seen().videoOn }
        assertEquals(LinkHealth.OK, seen().health)
        Rtc.videoLimit = null
        eventually("large picture again") { seen().videoLimit == null && seen().videoOn && maxOf(seen().videoWidth, seen().videoHeight) > 600 }
        parent.on { (parent.monitor as ParentMonitor).setWant("p", Want()) }

        val stable = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < stable) {
            assertTrue("stays connected: ${seen()}", seen().health == LinkHealth.OK && seen().route == Route.RELAY)
            Thread.sleep(250)
        }
    }

    /** Nobody enters a key, and the relay has not much left for this month: the sound must work, and the parents see why there is no picture. */
    @Test fun relayForEverybodyCarriesSound() {
        relayServer()
        val server = "ws://127.0.0.1:8082"
        Rtc.onlyRelay = true
        MonitorService.cameraReady = true
        val baby = Phone(Role.BABY, "baby")
        val parent = Phone(Role.PARENT, "parent")
        val key = Crypto.randomBytes(32).toBase64()
        baby.start(StoredPair("p", "Parent", Role.BABY, key, server))
        parent.start(StoredPair("p", "Baby", Role.PARENT, key, server))
        fun seen() = parent.state().babies.single()
        eventually("connected through the relay") { seen().health == LinkHealth.OK && seen().route == Route.RELAY }
        eventually("video allowed") { seen().videoAllowed }
        parent.on { (parent.monitor as ParentMonitor).setWant("p", Want(video = true)) }
        eventually("only sound") { seen().videoLimit == 0 }
        val stable = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < stable) {
            assertTrue("sound goes on: ${seen()}", seen().health == LinkHealth.OK && !seen().videoOn)
            Thread.sleep(250)
        }
    }

    /** The server that relays fails in the middle of the night. The other one takes over before an alarm is due. */
    @Test fun anotherRelayTakesOver() {
        val server = relayServer()
        assumeTrue("no root", device.executeShellCommand("su 0 id").contains("uid=0"))
        Rtc.onlyRelay = true
        val baby = Phone(Role.BABY, "baby")
        val parent = Phone(Role.PARENT, "parent")
        for (p in listOf(baby, parent)) p.set { it.copy(warnSeconds = 10, alarmSeconds = 30) }
        val key = Crypto.randomBytes(32).toBase64()
        baby.start(StoredPair("p", "Parent", Role.BABY, key, server, relayKey))
        parent.start(StoredPair("p", "Baby", Role.PARENT, key, server, relayKey))
        fun seen() = parent.state().babies.single()
        eventually("connected through a relay") { seen().health == LinkHealth.OK && seen().route == Route.RELAY }
        eventually("both relays are known") { listOf(baby, parent).all { p -> p.on { p.signaling.iceServers("p").count { it.credential != null } == 2 } } }
        try {
            for ((round, ports) in listOf(listOf(3478, 8080), listOf(3479, 8081)).withIndex()) { // one of the two rounds hits the one in use
                Thread.sleep(3000)
                ports.forEach { firewall("-I INPUT -p tcp --sport $it -j DROP"); firewall("-I INPUT -p udp --sport $it -j DROP") }
                val start = SystemClock.elapsedRealtime()
                var worst = 0
                while (SystemClock.elapsedRealtime() - start < 40_000) {
                    worst = maxOf(worst, seen().secondsSilent)
                    assertFalse("alarm in round $round: ${parent.state()}", parent.state().problems.any { it.reason.urgent })
                    Thread.sleep(250)
                }
                assertEquals(LinkHealth.OK, seen().health)
                android.util.Log.i("schlummerfunk", "TEST server $round failed, silence of at most $worst s")
                firewall("-F INPUT")
                Thread.sleep(25_000) // it is back, and the phones have noticed
            }
        } finally { firewall("-F INPUT") }
    }

    /** Entering the key is enough, on either phone, and nobody has to pair again. */
    @Test fun relayKeyInSettings() {
        val baby = startParentWithUserInterface(relayServer())
        fun state() = client.state.value
        eventually("no relay without a key") { state().serverConnected == true && !state().relayAvailable && !state().pairs.single().hasRelayKey }

        baby.enterKey(relayKey)
        eventually("the baby phone passes the key on") { state().relayAvailable && state().pairs.single().hasRelayKey }

        client.send(Command.Save(state().settings.copy(relayKey = "this-is-the-wrong-key")))
        eventually("wrong key") { state().relayKeyRejected && !state().relayAvailable }
        client.send(Command.Save(state().settings.copy(relayKey = " $relayKey ")))
        eventually("right key") { state().relayAvailable && !state().relayKeyRejected }
        assertEquals("monitoring was never interrupted", LinkHealth.OK, state().babies.single().health)
        assertEquals("same pair", 1, state().pairs.size)
    }

    /** Both parents scan the same code at the same time. A third phone gets its own while the baby phone is watching. */
    @Test fun severalParents() {
        val url = InstrumentationRegistry.getArguments().getString("server").orEmpty()
        val baby = Phone(Role.BABY, "baby")
        val port = baby.on { baby.signaling.listen(0) }
        baby.set { it.copy(server = url) }
        val babyPairs = mutableListOf<StoredPair>()
        fun invite() = baby.on {
            baby.pairing?.close()
            // With a server only that way, because there the phones used to get in each other's way.
            baby.pairing = Pairing.asBaby(baby.signaling, baby.store.data.settings, if (url.isEmpty()) listOf("127.0.0.1") else emptyList(), port) { babyPairs += it }
            Invite.decode(baby.pairing!!.state.code)!!
        }
        val pairs = java.util.concurrent.ConcurrentHashMap<Phone, StoredPair>()
        fun scan(p: Phone, code: Invite) = p.on { p.pairing = Pairing.asParent(p.signaling, p.store.data.settings, code) { pairs[p] = it } }
        val mum = Phone(Role.PARENT, "Mum"); val dad = Phone(Role.PARENT, "Dad")
        val code = invite()
        listOf(mum, dad).forEach { scan(it, code) }
        repeat(2) {
            eventually("question ${it + 1}") { baby.on { baby.pairing!!.state.phase } == PairingPhase.CONFIRM }
            val asked = baby.on { baby.pairing!!.state }
            val phone = listOf(mum, dad).single { p -> p.name == asked.peerName }
            assertEquals("digits", asked.compare, phone.on { phone.pairing!!.state.compare })
            Thread.sleep(3000)
            baby.on { baby.pairing!!.answer(true) }
        }
        eventually("both paired") { pairs.size == 2 && babyPairs.size == 2 }
        assertEquals("the same pairs", babyPairs.map { it.id }.toSet(), pairs.values.map { it.id }.toSet())

        fun run(p: Phone, pair: StoredPair) { p.on { p.pairing!!.close(); p.pairing = null }; p.start(pair) }
        baby.watch()
        baby.on {
            baby.store.update { it.copy(pairs = babyPairs.toList()) }
            babyPairs.forEach { baby.signaling.add(it.id, PairKeys(java.util.Base64.getDecoder().decode(it.key)), it.server, null) }
        }
        listOf(mum, dad).forEach { run(it, pairs[it]!!) }
        fun hears(p: Phone) = p.state().babies.single().run { health == LinkHealth.OK && level > -90 }
        eventually("both hear the baby") { hears(mum) && hears(dad) }

        val grandma = Phone(Role.PARENT, "Grandma")
        scan(grandma, invite())
        eventually("question while watching") { baby.on { baby.pairing!!.state.phase } == PairingPhase.CONFIRM }
        baby.on { baby.pairing!!.answer(true) }
        eventually("third is paired") { pairs.containsKey(grandma) && babyPairs.size == 3 }
        baby.on {
            baby.store.update { it.copy(pairs = babyPairs.toList()) }
            babyPairs.last().let { baby.signaling.add(it.id, PairKeys(java.util.Base64.getDecoder().decode(it.key)), it.server, null) }
        }
        run(grandma, pairs[grandma]!!)
        eventually("all three hear the baby") { listOf(mum, dad, grandma).all(::hears) }
        repeat(20) { assertTrue("and stay connected", listOf(mum, dad, grandma).all(::hears)); Thread.sleep(500) }
        assertEquals(3, baby.state().listeners.size)
    }

    /** Night light, a pause for the alerts, and a browser that may only watch. */
    @Test fun lightPauseAndViewer() = Inbox().use { inbox ->
        MonitorService.cameraReady = true
        val baby = Phone(Role.BABY, "baby"); val parent = Phone(Role.PARENT, "parent"); val viewer = Phone(Role.PARENT, "viewer")
        val port = baby.on { baby.signaling.listen(0) }
        val lan = listOf("127.0.0.1:$port")
        val key = Crypto.randomBytes(32).toBase64(); val viewerKey = Crypto.randomBytes(32).toBase64()
        baby.start(StoredPair("p", "Parent", Role.BABY, key, ""))
        baby.on {
            baby.store.update { it.copy(pairs = it.pairs + StoredPair("v", "Browser", Role.BABY, viewerKey, "", viewer = true)) }
            baby.signaling.add("v", PairKeys(java.util.Base64.getDecoder().decode(viewerKey)), "", null)
        }
        fun monitor(p: Phone) = p.monitor as ParentMonitor
        viewer.start(StoredPair("v", "Baby", Role.PARENT, viewerKey, "", lan = lan))
        eventually("the browser is connected") { baby.state().listeners.singleOrNull()?.viewer == true && viewer.state().babies.single().videoAllowed }
        assertTrue("a browser is no parent phone", baby.on { (baby.monitor as BabyMonitor).somebodyMissing })
        parent.start(StoredPair("p", "Baby", Role.PARENT, key, "", lan = lan))
        eventually("the parent phone, too") { parent.state().babies.single().run { health == LinkHealth.OK && level > -90 } }
        assertFalse(baby.on { (baby.monitor as BabyMonitor).somebodyMissing })

        viewer.on { monitor(viewer).setWant("v", Want(video = true, torch = true)) }
        eventually("the browser gets a picture") { viewer.state().babies.single().videoWidth > 0 }
        viewer.state().babies.single().run { assertEquals("4:3, $videoWidth x $videoHeight", 4 * minOf(videoWidth, videoHeight), 3 * maxOf(videoWidth, videoHeight)) }

        parent.on { monitor(parent).light("p", 40, 30) }
        eventually("light") { baby.state().light == 40 && parent.state().babies.single().light == 40 }
        viewer.on { monitor(viewer).light("v", 90, 0); monitor(viewer).sound("v", true, "white", 20, 0, "", "") }
        Thread.sleep(3000)
        assertTrue("a browser decides nothing", baby.state().run { light == 40 && !soundOn })
        parent.on { monitor(parent).light("p", 0, 0) }
        eventually("dark") { baby.state().light == 0 }

        fun rings() = parent.state().run { ringing && problems.any { it.reason == AlarmReason.NOISE } }
        parent.set { it.copy(noiseAlert = true) }
        parent.on { monitor(parent).pause("p", true) }
        eventually("pause") { parent.state().babies.single().pausedLatest > 0 }
        val room = Rtc.babyVoice
        Rtc.babyVoice = { buffer -> for (i in 0 until buffer.capacity() / 2) { buffer.put(2 * i, 0); buffer.put(2 * i + 1, if (i % 16 < 8) 0x20 else 0xE0.toByte()) } }
        repeat(20) { assertFalse("pause", rings()); Thread.sleep(500) }
        parent.on { monitor(parent).pause("p", false) }
        eventually("rings again") { rings() }
        Rtc.babyVoice = room

        parent.stop(byUser = true)
        eventually("only the browser is left") { baby.state().listeners.singleOrNull()?.viewer == true && baby.on { (baby.monitor as BabyMonitor).somebodyMissing } }
        baby.set { it.copy(babyName = "Mia", reach = Reach(ntfyUrl = inbox.url, delayMinutes = 0)) }
        eventually("the baby phone looks after itself") { baby.state().run { alone && micLevel != null } }
        viewer.stop(byUser = true)
        eventually("and still hears without the browser") { baby.state().run { alone && listeners.isEmpty() && micLevel != null && micLevel in -90f..-40f } }
    }

    /** With a real browser: ci/emulator-test.sh opens the page of the server and passes on its code. */
    @Test fun browserWatches() {
        val arguments = InstrumentationRegistry.getArguments()
        val code = arguments.getString("watch")
        assumeTrue("no browser", code != null)
        client.send(Command.SetRole(Role.BABY))
        client.send(Command.Save(client.state.value.settings.copy(server = arguments.getString("server").orEmpty())))
        client.send(Command.SetProfile(null, "Mia", "", ""))
        client.send(Command.JoinInvite("schlummerfunk://pair?d=AAAA"))
        eventually("another code is refused") { client.state.value.pairing?.phase == PairingPhase.INVALID }
        client.send(Command.JoinInvite(code!!))
        eventually("paired") { client.state.value.run { pairing?.phase == PairingPhase.DONE && pairs.singleOrNull()?.viewer == true } }
        client.send(Command.EndPairing)
        tap(R.string.start)
        eventually("the browser watches", 60) { client.state.value.listeners.singleOrNull()?.run { viewer && watching } == true }
        // The microphone of an emulator often delivers only zeros. Then the baby phone starts its audio again, and the browser must come back.
        SystemClock.sleep(20_000)
        eventually("it still does", 30) { client.state.value.listeners.singleOrNull()?.watching == true }
        screenshot("9-browser")
    }

    /** Nothing on the baby phone may wake the child, and the parents know what still can. */
    @Test fun babyPhoneIsQuiet() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val clock = context.getSystemService(android.app.AlarmManager::class.java)
        context.getSystemService(AudioManager::class.java).ringerMode = AudioManager.RINGER_MODE_NORMAL
        device.executeShellCommand("cmd notification disallow_dnd ${context.packageName}")
        device.executeShellCommand("appops set ${context.packageName} SCHEDULE_EXACT_ALARM allow")
        val baby = Phone(Role.BABY, "baby"); val parent = Phone(Role.PARENT, "parent")
        val port = baby.on { baby.signaling.listen(0) }
        val key = Crypto.randomBytes(32).toBase64()
        baby.start(StoredPair("p", "Parent", Role.BABY, key, ""))
        parent.start(StoredPair("p", "Baby", Role.PARENT, key, "", lan = listOf("127.0.0.1:$port")))
        fun seen() = parent.state().babies.single()
        eventually("connected") { seen().health == LinkHealth.OK }
        eventually("parents are warned") { seen().loud && seen().gaps.isEmpty() }
        // The user has switched on "do not disturb", and favourites may ring.
        val shell = android.os.Build.VERSION.SDK_INT >= 30 // Android 10 has no such command
        if (shell) device.executeShellCommand("cmd notification set_dnd priority") else {
            baby.set { it.copy(quietPhone = false) }
            device.executeShellCommand("cmd notification allow_dnd ${context.packageName}")
            eventually("allowed") { manager.isNotificationPolicyAccessGranted }
            manager.setInterruptionFilter(android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        }
        eventually("parents hear of the exceptions") { seen().loud && seen().gaps.isNotEmpty() }
        android.util.Log.i("schlummerfunk", "TEST exceptions ${seen().gaps}")
        device.executeShellCommand("cmd notification allow_dnd ${context.packageName}")
        baby.set { it.copy(quietPhone = true) }
        eventually("nobody gets through") { !seen().loud && seen().gaps.isEmpty() }
        if (android.os.Build.VERSION.SDK_INT >= 30) manager.consolidatedNotificationPolicy.priorityCategories.let { c ->
            assertEquals("only alarms and media: $c", 0, c and android.app.NotificationManager.Policy.PRIORITY_CATEGORY_CALLS)
            assertEquals("only alarms and media: $c", 0, c and android.app.NotificationManager.Policy.PRIORITY_CATEGORY_REPEAT_CALLERS)
        }
        assertEquals(1, manager.automaticZenRules.size)
        assertFalse(monster.hexe.schlummerfunk.monitor.Quiet.mutesUs(manager))
        monster.hexe.schlummerfunk.monitor.Quiet.page(context)?.let {
            context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); Thread.sleep(4000); screenshot("9-profile"); device.pressHome()
        }
        // The sound for the baby is not silenced.
        parent.on { (parent.monitor as ParentMonitor).sound("p", true, "pink", 30, 0) }
        eventually("rain") { baby.on { (baby.monitor as BabyMonitor).soothes } }
        parent.on { (parent.monitor as ParentMonitor).sound("p", false, "pink", 30, 0) }

        val at = System.currentTimeMillis() + 3600_000
        val ring = android.app.PendingIntent.getBroadcast(context, 77, Intent("none").setPackage(context.packageName), android.app.PendingIntent.FLAG_IMMUTABLE)
        clock.setAlarmClock(android.app.AlarmManager.AlarmClockInfo(at, null), ring)
        eventually("alarm clock is shown") { seen().alarmAt == at }
        clock.cancel(ring)
        eventually("alarm clock is gone") { seen().alarmAt == 0L }
        baby.stop()
        Thread.sleep(2000)
        assertEquals("the user's own profile stays", android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY, manager.currentInterruptionFilter)
        if (shell) device.executeShellCommand("cmd notification set_dnd off") else manager.setInterruptionFilter(android.app.NotificationManager.INTERRUPTION_FILTER_ALL)
        eventually("as before") { manager.currentInterruptionFilter == android.app.NotificationManager.INTERRUPTION_FILTER_ALL }

        // Without a profile of the user, the one of this app is enough.
        baby.watch()
        eventually("silenced") { manager.currentInterruptionFilter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL }
        assertEquals("the same profile again", 1, manager.automaticZenRules.size)
        baby.stop()
        eventually("sounds again") { manager.currentInterruptionFilter == android.app.NotificationManager.INTERRUPTION_FILTER_ALL }

        // On the parent phone it must not silence the baby unnoticed.
        fun disturbed() = parent.state().problems.any { it.reason == AlarmReason.DISTURBED }
        assertFalse(disturbed())
        manager.setInterruptionFilter(android.app.NotificationManager.INTERRUPTION_FILTER_NONE)
        eventually("parents learn that their phone is silent") { disturbed() }
        manager.setInterruptionFilter(android.app.NotificationManager.INTERRUPTION_FILTER_ALL)
        eventually("fine again") { !disturbed() }
    }

    /** "Alerts only": nobody hears the baby, so it must ring for as long as the baby cries. */
    @Test fun alertsLastAsLongAsTheNoise() {
        val baby = Phone(Role.BABY, "baby"); val parent = Phone(Role.PARENT, "parent")
        val port = baby.on { baby.signaling.listen(0) }
        val key = Crypto.randomBytes(32).toBase64()
        parent.set { it.copy(playback = monster.hexe.schlummerfunk.common.Playback.ALERTS) }
        baby.start(StoredPair("p", "Parent", Role.BABY, key, ""))
        parent.start(StoredPair("p", "Baby", Role.PARENT, key, "", lan = listOf("127.0.0.1:$port")))
        eventually("connected") { parent.state().babies.single().run { health == LinkHealth.OK && level > -90 } }
        fun rings() = parent.state().run { ringing && problems.any { it.reason == AlarmReason.NOISE } }
        fun tone() = parent.on { (parent.monitor as ParentMonitor).tone }
        assertFalse(rings())
        val room = Rtc.babyVoice
        Rtc.babyVoice = { buffer -> for (i in 0 until buffer.capacity() / 2) { buffer.put(2 * i, 0); buffer.put(2 * i + 1, if (i % 16 < 8) 0x20 else 0xE0.toByte()) } }
        eventually("rings") { rings() }
        assertEquals(monster.hexe.schlummerfunk.monitor.AlarmPlayer.Tone.CHIME, tone())
        val end = SystemClock.elapsedRealtime() + 50_000
        while (SystemClock.elapsedRealtime() < end) { assertTrue("still rings", rings()); Thread.sleep(500) }
        eventually("more clearly after a minute", 20) { tone() == monster.hexe.schlummerfunk.monitor.AlarmPlayer.Tone.ALARM }
        Rtc.babyVoice = room
        eventually("ends with the noise", 45) { !rings() }
    }

    /** A quiet tone of some seconds. */
    private fun wav(seconds: Int): ByteArray {
        val data = ByteArray(44100 * 2 * seconds) { i -> if (i % 2 == 0) 0 else if (i / 2 % 100 < 50) 4 else -4 }
        return java.nio.ByteBuffer.allocate(44 + data.size).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data.size); put("WAVEfmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
            putInt(44100); putInt(88200); putShort(2); putShort(16); put("data".toByteArray()); putInt(data.size); put(data)
        }.array()
    }

    /** A web service that notes every message. */
    private class Inbox : AutoCloseable {
        private val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val url = "$base/baby"
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** Answer for a path. */
        @Volatile var answer: (String) -> String = { "" }
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
        init {
            kotlin.concurrent.thread {
                try {
                    while (true) server.accept().use { s ->
                        val input = s.getInputStream().buffered()
                        fun line() = buildString { while (true) { val c = input.read(); if (c < 0 || c == 10) break; if (c != 13) append(c.toChar()) } }
                        val path = line().substringBeforeLast(' ')
                        var length = 0
                        while (true) { val l = line(); if (l.isEmpty()) break; if (l.startsWith("Content-Length:", true)) length = l.substringAfter(':').trim().toInt() }
                        val body = ByteArray(length) { input.read().toByte() }.decodeToString()
                        if (!path.startsWith("GET")) { paths += path; messages += body }
                        val reply = answer(path).toByteArray()
                        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${reply.size}\r\nConnection: close\r\n\r\n".toByteArray() + reply)
                    }
                } catch (_: java.io.IOException) { } // closed
            }
        }
        override fun close() = server.close()
    }

    /** No parent phone at all: the baby phone listens itself, writes and calls. */
    @Test fun babyPhoneAlone() = Inbox().use { inbox ->
        for (p in listOf(Manifest.permission.CALL_PHONE, Manifest.permission.SEND_SMS, Manifest.permission.ANSWER_PHONE_CALLS)) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, p)
        val baby = Phone(Role.BABY, "baby")
        baby.set { it.copy(babyName = "Mia", reach = Reach(ntfyUrl = inbox.url)) }
        baby.watch()
        eventually("listens") { baby.state().run { alone && micLevel != null && micLevel < -40 } }
        Thread.sleep(8000)
        assertTrue("quiet: ${inbox.messages}", inbox.messages.isEmpty())
        Rtc.babyVoice = { buffer -> for (i in 0 until buffer.capacity() / 2) { buffer.put(2 * i, 0); buffer.put(2 * i + 1, if (i % 16 < 8) 0x20 else 0xE0.toByte()) } }
        eventually("message") { inbox.messages.isNotEmpty() }
        assertTrue(inbox.messages[0], "Mia" in inbox.messages[0])
        Thread.sleep(15_000)
        assertEquals("not again at once", 1, inbox.messages.size)
        baby.stop()

        inbox.messages.clear(); inbox.paths.clear()
        Telegram.api = inbox.base
        baby.on { baby.notifier.send(Reach(telegramToken = "1:key", telegramChat = "7"), "Hello", 0, Channel.TELEGRAM) }
        eventually("Telegram") { inbox.messages.size == 1 && baby.notifier.results[Channel.TELEGRAM] == true }
        assertEquals("POST /bot1:key/sendMessage", inbox.paths[0])
        baby.on { baby.notifier.send(Reach(matrixUrl = inbox.base, matrixToken = "secret", matrixRoom = "!room:example.org", matrixTo = "@ann:example.org"), "Hello", 0, Channel.MATRIX) }
        eventually("Matrix") { inbox.messages.size == 2 && baby.notifier.results[Channel.MATRIX] == true }
        assertTrue(inbox.paths[1], inbox.paths[1].startsWith("PUT /_matrix/client/v3/rooms/%21room%3Aexample.org/send/m.room.message/"))

        WhatsApp.meta = inbox.base
        baby.on { baby.notifier.send(Reach(whatsappMeta = true, whatsappTo = "+43 660 1234567", whatsappFrom = "12345", whatsappToken = "secret", whatsappTemplate = "baby:de"), "Hello", 0, Channel.WHATSAPP) }
        eventually("WhatsApp through Meta") { inbox.messages.size == 3 && baby.notifier.results[Channel.WHATSAPP] == true }
        assertEquals("POST /12345/messages", inbox.paths[2])
        WhatsApp.callMeBot = inbox.base
        inbox.answer = { if ("phone=%2B436601234567&text=Hello&apikey=42" in it) "Message queued." else "<b>APIKey is invalid.</b>" }
        for ((key, ok) in listOf("41" to false, "42" to true)) {
            baby.on { baby.notifier.send(Reach(whatsappTo = "+43 660 1234567", whatsappKey = key), "Hello", 0, Channel.WHATSAPP) }
            eventually("CallMeBot with $key") { baby.notifier.results[Channel.WHATSAPP] == ok }
        }
        inbox.answer = { "" }

        val telephony = context.getSystemService(android.telephony.TelephonyManager::class.java)
        assumeTrue("no telephone", telephony.simState == android.telephony.TelephonyManager.SIM_STATE_READY)
        val reach = Reach(contacts = listOf(Contact("Oma", "+1 555 1234567", call = true, sms = true)))
        baby.on { baby.notifier.send(reach, "Test", 0, Channel.SMS) }
        eventually("SMS", 70) { baby.notifier.results[Channel.SMS] == true }
        val voice = context.getSystemService(AudioManager::class.java)
        fun callVolume() = voice.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
        val before = callVolume()
        baby.on { baby.notifier.send(reach, "Test", 0, calls = false) }
        Thread.sleep(3000)
        assertFalse("a low battery calls nobody", baby.notifier.inCall)
        baby.on { baby.notifier.send(reach, "Test", 0, Channel.CALL, quietly = true) }
        eventually("calls") { baby.notifier.inCall && baby.notifier.calling }
        eventually("quietly") { callVolume() == voice.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL) }
        screenshot("7-call")
        @Suppress("DEPRECATION") context.getSystemService(android.telecom.TelecomManager::class.java).endCall()
        eventually("call ends") { !baby.notifier.inCall && !baby.notifier.calling }
        eventually("old volume") { callVolume() == before }
        assertEquals(true, baby.notifier.results[Channel.CALL])
    }

    /** The alarm rings on the parent phone, and nobody is there. */
    @Test fun nobodySilencesTheAlarm() = Inbox().use { inbox ->
        val baby = Phone(Role.BABY, "baby")
        val parent = Phone(Role.PARENT, "parent")
        val port = baby.on { baby.signaling.listen(0) }
        val key = Crypto.randomBytes(32).toBase64()
        parent.set { it.copy(reach = Reach(ntfyUrl = inbox.url, delayMinutes = 1, repeatMinutes = 1)) }
        fun start() = baby.start(StoredPair("p", "Parent", Role.BABY, key, ""))
        start()
        parent.start(StoredPair("p", "Mia", Role.PARENT, key, "", lan = listOf("127.0.0.1:$port")))
        eventually("connected") { parent.state().babies.single().health == LinkHealth.OK }
        baby.stop()
        eventually("alarm") { parent.state().ringing }
        val rings = SystemClock.elapsedRealtime()
        eventually("somebody else is told", 80) { inbox.messages.isNotEmpty() }
        val took = SystemClock.elapsedRealtime() - rings
        assertTrue("after $took ms", took in 55_000..70_000)
        assertTrue(inbox.messages[0], "Mia" in inbox.messages[0])
        parent.on { (parent.monitor as ParentMonitor).silence() }
        Thread.sleep(65_000)
        assertEquals("silenced: nobody else", 1, inbox.messages.size)
    }

    /** Android's audio service crashes now and then. WebRTC does not survive that by itself. */
    @Test fun audioServiceDies() {
        assumeTrue("no root", device.executeShellCommand("su 0 id").contains("uid=0"))
        val baby = Phone(Role.BABY, "baby")
        val parent = Phone(Role.PARENT, "parent")
        val port = baby.on { baby.signaling.listen(0) }
        val key = Crypto.randomBytes(32).toBase64()
        baby.start(StoredPair("p", "Parent", Role.BABY, key, ""))
        parent.start(StoredPair("p", "Baby", Role.PARENT, key, "", lan = listOf("127.0.0.1:$port")))
        fun seen() = parent.state().babies.single()
        fun plays() = parent.on { (parent.monitor as ParentMonitor).plays }
        eventually("connected") { seen().health == LinkHealth.OK && plays() }
        val before = device.executeShellCommand("pidof audioserver").trim()
        device.executeShellCommand("su 0 kill -9 $before")
        eventually("audio service is back") { device.executeShellCommand("pidof audioserver").trim().let { it.isNotEmpty() && it != before } }
        val start = SystemClock.elapsedRealtime()
        Thread.sleep(8000)
        eventually("sound works again", 100) { seen().health == LinkHealth.OK && seen().micOk && plays() && parent.state().problems.none { it.reason.urgent } }
        Thread.sleep(8000)
        assertTrue("and stays: ${parent.state()}", seen().micOk && plays())
        android.util.Log.i("schlummerfunk", "TEST audio works again after ${SystemClock.elapsedRealtime() - start - 8000} ms")
    }

    /** The system ends the app of the parents at night. It must come back without help. */
    @Test fun parentProcessIsKilled() {
        assumeTrue("no root", device.executeShellCommand("su 0 id").contains("uid=0"))
        device.executeShellCommand("dumpsys deviceidle whitelist +${context.packageName}")
        startParentWithUserInterface()
        fun pid() = device.executeShellCommand("pidof ${context.packageName}:monitor").trim()
        device.pressHome()
        Thread.sleep(2000)
        val before = pid()
        assertTrue(before.isNotEmpty())
        device.executeShellCommand("su 0 kill -9 $before")
        val start = SystemClock.elapsedRealtime()
        eventually("another process", 100) { pid().let { it.isNotEmpty() && it != before } }
        eventually("monitoring goes on", 100) { client.state.value.run { running && babies.singleOrNull()?.health == LinkHealth.OK } }
        android.util.Log.i("schlummerfunk", "TEST killed app is back after ${SystemClock.elapsedRealtime() - start} ms")
    }

    @Test fun soundRecognition() {
        val recognizer = SoundRecognizer(context)
        val tone = ByteArray(16000 * 2 * 2) { i -> val s = i / 2; if (i % 2 == 0) 0 else if (s % 16 < 8) 0x20 else 0xE0.toByte() }
        recognizer.window.onSamples(tone, 16000, 1)
        assertFalse(recognizer.working)
        val start = SystemClock.elapsedRealtime()
        recognizer.listen()
        eventually("the model runs", 20) { recognizer.verdict() != null }
        assertTrue("no failure", recognizer.working)
        assertFalse("a tone is not certainly something else than the baby", recognizer.verdict()!!.other)
        android.util.Log.i("schlummerfunk", "TEST recognised as ${recognizer.verdict()} after ${SystemClock.elapsedRealtime() - start} ms")
        recognizer.close()
    }

    /** Needs root, which emulator images without Play Store offer. */
    private fun firewall(rule: String) {
        // The phones may well find each other over IPv6.
        for (tool in listOf("iptables", "ip6tables")) device.executeShellCommand("su 0 $tool -w 5 $rule")
        val rules = listOf("iptables", "ip6tables").map { device.executeShellCommand("su 0 $it -w 5 -S INPUT") }
        if (rule.startsWith("-I")) assertTrue("firewall does not work: $rules", rules.all { "DROP" in it })
    }

    @Test fun badNetwork() {
        assumeTrue("no root", device.executeShellCommand("su 0 id").contains("uid=0"))
        val baby = Phone(Role.BABY, "baby")
        val parent = Phone(Role.PARENT, "parent")
        val port = baby.on { baby.signaling.listen(0) }
        val key = Crypto.randomBytes(32).toBase64()
        baby.start(StoredPair("p", "Parent", Role.BABY, key, ""))
        parent.start(StoredPair("p", "Baby", Role.PARENT, key, "", lan = listOf("127.0.0.1:$port")))
        fun seen() = parent.state().babies.single()
        try {
            eventually("connected") { seen().health == LinkHealth.OK }

            // Every fourth packet is lost for 30 seconds: no alarm.
            firewall("-I INPUT -p udp -m statistic --mode random --probability 0.25 -j DROP")
            val end = SystemClock.elapsedRealtime() + 30_000
            while (SystemClock.elapsedRealtime() < end) {
                assertTrue("alarm because of packet loss", seen().health != LinkHealth.LOST)
                Thread.sleep(250)
            }
            firewall("-D INPUT -p udp -m statistic --mode random --probability 0.25 -j DROP")
            eventually("normal again") { seen().health == LinkHealth.OK }

            // A network without UDP: the sound takes the emergency path in time.
            firewall("-I INPUT -p udp -j DROP")
            eventually("emergency path") { seen().route == Route.BACKUP && seen().health == LinkHealth.OK }
            val stable = SystemClock.elapsedRealtime() + 20_000
            while (SystemClock.elapsedRealtime() < stable) {
                assertTrue("no alarm: ${parent.state()}", seen().health == LinkHealth.OK && !parent.state().ringing)
                Thread.sleep(250)
            }

            // Nothing gets through: alarm. Then everything heals without help.
            firewall("-I INPUT -p tcp --dport $port -j DROP")
            eventually("alarm") { parent.state().ringing }
            Thread.sleep(20_000)
            firewall("-D INPUT -p udp -j DROP")
            firewall("-D INPUT -p tcp --dport $port -j DROP")
            val restored = SystemClock.elapsedRealtime()
            eventually("heals", 60) { seen().health == LinkHealth.OK && seen().route == Route.LOCAL && !parent.state().ringing }
            android.util.Log.i("schlummerfunk", "TEST healed after ${SystemClock.elapsedRealtime() - restored} ms")
        } finally {
            firewall("-F INPUT")
        }
    }

    @Test fun babyPhoneWithUserInterface() {
        device.wait(Until.hasObject(By.text(context.getString(R.string.welcome))), 10_000)
        screenshot("1-welcome")
        tap(R.string.role_baby)
        tap(R.string.pair_add_parent)
        eventually("code") { client.state.value.pairing?.phase == PairingPhase.SHOW_CODE }
        screenshot("2-code")
        val parent = Phone(Role.PARENT, "parent")
        var pair: StoredPair? = null
        val invite = Invite.decode(client.state.value.pairing!!.code)!!
        assertTrue("addresses in the code: ${invite.lan}", invite.lan.isNotEmpty() && LanAddress.own().isNotEmpty())
        parent.on { parent.pairing = Pairing.asParent(parent.signaling, parent.store.data.settings, invite) { pair = it } }
        eventually("question on the baby phone") { client.state.value.pairing?.phase == PairingPhase.CONFIRM }
        val digits = client.state.value.pairing!!.compare
        assertTrue("digits: $digits", digits.length == 7 && digits == parent.on { parent.pairing!!.state.compare })
        screenshot("3-confirm")
        tap(R.string.allow)
        eventually("both paired") { pair != null && client.state.value.pairs.size == 1 }
        assertEquals("both know the same pair", pair!!.id, client.state.value.pairs.single().id)
        tap(R.string.ok)
        screenshot("4-home")
        tap(R.string.role_parent)
        eventually("now a parent phone") { client.state.value.role == Role.PARENT }
        screenshot("4-home-parent")
        tap(R.string.role_baby)
        eventually("a baby phone again") { client.state.value.role == Role.BABY && client.state.value.pairs.size == 1 }
        tap(R.string.check_short)
        screenshot("4a-check")
        device.pressBack()
        tap(R.string.settings)
        screenshot("4b-settings")
        device.pressBack()
        client.send(Command.SetProfile(null, "Mia", "🦊", ""))
        tap(R.string.baby_profile_text)
        screenshot("4c-profile")
        tap(R.string.cancel)
        tap(R.string.reach_open)
        client.send(Command.Save(client.state.value.settings.copy(reach = Reach(on = false, contacts = listOf(Contact("Oma", "+43 1 2345678"))))))
        eventually("contact") { client.state.value.settings.reach.contacts.size == 1 }
        screenshot("4d-reach")
        Inbox().use { telegram ->
            Telegram.api = telegram.base
            var updates = ""
            telegram.answer = { if ("getMe" in it) """{"ok":true,"result":{"id":1,"username":"our_baby_bot"}}""" else """{"ok":true,"result":[$updates]}""" }
            val token = "123456:ABC-DEF1234ghIkl-zyx57W2v1u123ew11"
            client.send(Command.Save(client.state.value.settings.run { copy(reach = reach.copy(telegramToken = token)) }))
            tap("Telegram")
            tap(R.string.show_qr)
            screenshot("4e-telegram")
            updates = """{"update_id":1,"message":{"chat":{"id":7,"first_name":"Ann"},"text":"/start ${Telegram.code}"}}"""
            eventually("the chat is found") { client.state.value.settings.reach.run { telegramChat == "7" && telegramName == "Ann" } }
            tap("Telegram") // closes it
            screenshot("4f-chats")
            tap("WhatsApp")
            screenshot("4g-whatsapp")
        }
        device.pressBack()
        tap(R.string.start)
        eventually("service runs") { client.state.value.running }
        parent.on { parent.pairing!!.close() }
        parent.start(pair)
        eventually("connected to the service") { parent.state().babies.single().health == LinkHealth.OK }
        eventually("shown") { client.state.value.listeners.size == 1 }
        screenshot("5-baby-running")
        device.pressHome()
        SystemClock.sleep(8000)
        assertEquals("continues in the background", LinkHealth.OK, parent.state().babies.single().health)
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        tap(R.string.role_parent)
        screenshot("5a-change-role")
        assertTrue("asks before it stops", client.state.value.run { running && role == Role.BABY })
        tap(R.string.change_role)
        eventually("stopped and changed") { client.state.value.run { !running && role == Role.PARENT } }
        eventually("the parents know that it was on purpose", 10) { parent.state().babies.single().stopped }
    }

    private fun startParentWithUserInterface(server: String = ""): Phone {
        MonitorService.cameraReady = true // for the other phone
        val baby = Phone(Role.BABY, "baby")
        val port = baby.on { baby.signaling.listen(0) }
        baby.on { baby.store.update { it.copy(settings = it.settings.copy(server = server)) } }
        var pair: StoredPair? = null
        baby.on { baby.pairing = Pairing.asBaby(baby.signaling, baby.store.data.settings, listOf("127.0.0.1"), port) { pair = it } }
        val code = baby.on { baby.pairing!!.state.code }
        tap(R.string.role_parent)
        eventually("role") { client.state.value.role == Role.PARENT }
        client.send(Command.JoinInvite(code))
        eventually("question") { baby.on { baby.pairing!!.state.phase } == PairingPhase.CONFIRM }
        baby.on { baby.pairing!!.answer(true) }
        eventually("paired") { pair != null && client.state.value.pairs.size == 1 }
        client.send(Command.EndPairing)
        baby.start(pair!!)
        tap(R.string.start)
        eventually("connected") { client.state.value.babies.singleOrNull()?.health == LinkHealth.OK }
        return baby
    }

    @Test fun parentPhoneWithUserInterface() {
        val baby = startParentWithUserInterface()
        screenshot("6-parent-running")
        // As if the phone had restarted by itself and nobody has unlocked it.
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        MonitorService.remindLocked(context)
        eventually("calls for somebody") { manager.activeNotifications.any { it.id == 3 } }
        manager.cancel(3)
        tap(R.string.more)
        Thread.sleep(1500)
        screenshot("6a-parent-more")
        tap(R.string.more)
        tap(R.string.dark)
        screenshot("6b-night")
        device.pressBack()
        tap(R.string.video)
        eventually("video") { client.state.value.babies.single().videoWidth > 0 || !client.state.value.babies.single().videoAllowed }
        SystemClock.sleep(2000)
        screenshot("7-video")
        baby.stop()
        eventually("alarm") { client.state.value.ringing }
        SystemClock.sleep(1500)
        screenshot("8-alarm")
        client.send(Command.Silence)
        eventually("silenced") { !client.state.value.ringing }
        assertTrue("the problem is still shown", client.state.value.problems.isNotEmpty())
    }
}
