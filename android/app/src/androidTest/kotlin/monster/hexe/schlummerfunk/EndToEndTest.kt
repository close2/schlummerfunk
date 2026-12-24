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
        val store = on { Store(context, "$name.bin").apply { update { it.copy(role = role, settings = it.settings.copy(deviceName = name, server = "", warnSeconds = 5, alarmSeconds = 15)) } } }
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

        fun <T> on(block: () -> T): T = runBlocking { withContext(scope.coroutineContext) { block() } }
        fun state(): UiState = on { monitor!!.fill(UiState()) }
        val log = EventLog(context)

        fun start(pair: StoredPair) = on {
            store.update { it.copy(pairs = listOf(pair)) }
            val m = if (role == Role.BABY) BabyMonitor(context, scope, store, signaling, Networks(context, scope) {}, log) {}
                else ParentMonitor(context, scope, store, signaling, log) {}
            monitor = m
            m.start()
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
        override fun onServerError(url: String, code: String) {}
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

    private fun tap(text: Int) {
        val label = context.getString(text)
        // A card's title can have the same text as its button; the button comes last.
        repeat(8) { attempt ->
            val found = device.wait(Until.findObjects(By.text(label)), 10_000)?.lastOrNull()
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

        parent.on { (parent.monitor as ParentMonitor).sound("p", true, "pink", 10, 0) }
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
        eventually("server") { listOf(baby, parent).all { p -> p.on { p.signaling.relayOffered("p") == false } } }
        val end = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < end) {
            assertTrue("connected without the relay", seen().health != LinkHealth.OK)
            Thread.sleep(250)
        }

        baby.enterKey(relayKey)
        parent.enterKey(relayKey)
        val start = SystemClock.elapsedRealtime()
        eventually("connected through the relay") { seen().health == LinkHealth.OK }
        android.util.Log.i("schlummerfunk", "TEST relay works after ${SystemClock.elapsedRealtime() - start} ms")
        eventually("route") { seen().route == Route.RELAY }

        // From the baby: health needs its sound. A loud baby must be loud here.
        fun tone(buffer: java.nio.ByteBuffer) {
            for (i in 0 until buffer.capacity() / 2) { buffer.put(2 * i, 0); buffer.put(2 * i + 1, if (i % 16 < 8) 0x20 else 0xE0.toByte()) }
        }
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
        parent.on { (parent.monitor as ParentMonitor).setWant("p", Want()) }

        val stable = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < stable) {
            assertTrue("stays connected: ${seen()}", seen().health == LinkHealth.OK && seen().route == Route.RELAY)
            Thread.sleep(250)
        }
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

            // Nothing gets through: alarm. Then everything heals without help.
            firewall("-I INPUT -p udp -j DROP")
            firewall("-I INPUT -p tcp --dport $port -j DROP")
            eventually("alarm") { parent.state().ringing }
            Thread.sleep(20_000)
            firewall("-D INPUT -p udp -j DROP")
            firewall("-D INPUT -p tcp --dport $port -j DROP")
            val restored = SystemClock.elapsedRealtime()
            eventually("heals", 60) { seen().health == LinkHealth.OK && !parent.state().ringing }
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
        tap(R.string.check_short)
        screenshot("4a-check")
        device.pressBack()
        tap(R.string.settings)
        screenshot("4b-settings")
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
