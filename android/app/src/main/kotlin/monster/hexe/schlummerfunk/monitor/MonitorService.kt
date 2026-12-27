package monster.hexe.schlummerfunk.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.os.SystemClock
import android.view.Surface
import java.util.Base64
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import monster.hexe.schlummerfunk.IMonitor
import monster.hexe.schlummerfunk.IMonitorListener
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.AppJson
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.LogEntry
import monster.hexe.schlummerfunk.common.LogKind
import monster.hexe.schlummerfunk.common.PairInfo
import monster.hexe.schlummerfunk.common.PairingPhase
import monster.hexe.schlummerfunk.common.PairingState
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.connection.LanAddress
import monster.hexe.schlummerfunk.protocol.AlarmReason
import monster.hexe.schlummerfunk.protocol.Blobs
import monster.hexe.schlummerfunk.protocol.Fault
import monster.hexe.schlummerfunk.protocol.Invite
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.PairKeys
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.Signal
import monster.hexe.schlummerfunk.protocol.Signaling
import monster.hexe.schlummerfunk.protocol.parseHostPort
import monster.hexe.schlummerfunk.ui.AlarmActivity
import monster.hexe.schlummerfunk.ui.MainActivity

/** Runs in its own process and owns everything that must survive the night. */
class MonitorService : Service(), Signaling.Listener {
    enum class Cause { WATCHDOG, UPDATE, BOOT, KILLED }

    private lateinit var thread: HandlerThread
    private lateinit var scope: CoroutineScope
    private lateinit var store: Store
    private lateinit var log: EventLog
    private lateinit var awake: Awake
    private lateinit var watchdog: Watchdog
    private lateinit var networks: Networks
    private lateinit var discovery: Discovery
    private lateinit var blobs: Blobs
    private lateinit var notifier: Notifier
    private val listeners = object : RemoteCallbackList<IMonitorListener>() {
        override fun onCallbackDied(callback: IMonitorListener) { // the user interface has crashed
            if (registeredCallbackCount == 0) scope.launch { (monitor as? ParentMonitor)?.nobodyWatches(); visible = false }
        }
    }

    // Used on the monitor thread only.
    private var signaling: Signaling? = null
    private var signalingRole: Role? = null
    private var monitor: Monitor? = null
    private var pairing: Pairing? = null
    private var farewell: kotlinx.coroutines.Job? = null
    private var pairingError: PairingState? = null
    private var networksOn = false
    private var relayKeyRejected = false
    /** The user interface is on the screen. */
    private var visible = false
        set(value) { field = value; (monitor as? BabyMonitor)?.visible = value }
    private lateinit var home: SmartHome
    private var dirty = true
    private var lastJson = ""
    private var lastStatus = ""
    private var alarmShown: Set<AlarmReason> = emptySet()
    private var alarmTexts = emptyList<String>()

    override fun onCreate() {
        super.onCreate()
        Diag.init(this)
        Diag.log("service created, Android ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL}")
        createChannels(this)
        thread = HandlerThread("monitor", android.os.Process.THREAD_PRIORITY_AUDIO).apply { start() }
        scope = CoroutineScope(SupervisorJob() + Handler(thread.looper).asCoroutineDispatcher() +
            CoroutineExceptionHandler { _, e -> Diag.log("error: ${e.stackTraceToString().take(1500)}") }) // one bad message must not end the night
        store = Store(this)
        log = EventLog(this)
        notifier = Notifier(this, scope, log)
        blobs = blobs(this)
        home = SmartHome(scope, store) { dirty = true }
        // Left over from a crash. But then the child still sleeps next to the baby phone, so that waits until somebody opens the app.
        if (!store.data.running || store.data.role != Role.BABY) Quiet(this, store).off()
        MediaVolume(this, store).restore()
        if (!store.unreadable) store.data.let { d -> blobs.keepOnly((d.files.map { it.id } + d.pairs.map { it.photo } + d.settings.babyPhoto).toSet()) }
        awake = Awake(this)
        watchdog = Watchdog(this)
        networks = Networks(this, scope, ::onNetworkChange)
        discovery = Discovery(this, scope)
        scope.launch {
            var n = 0
            while (isActive) {
                delay(250)
                n++
                try {
                    (monitor as? BabyMonitor)?.sendLevel()?.also { dirty = true }
                    if (n % 2 == 0) tick()
                    publish()
                } catch (e: Exception) { // also a full storage
                    if (failures++ % 100 == 0) Diag.log("loop failed: ${e.stackTraceToString().take(1500)}")
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val stored = store.data
        when (intent?.action) {
            ACTION_START -> {
                val role = stored.role ?: return stopped(startId)
                if (!foreground(role, true)) return stopped(startId)
                getSystemService(NotificationManager::class.java).cancel(ID_RESUME)
                scope.launch { startMonitor(role) }
            }
            ACTION_SILENCE -> scope.launch { (monitor as? ParentMonitor)?.silence() }
            // Killed by the system or by the watchdog's receiver.
            else -> {
                val watch = intent?.getBooleanExtra(EXTRA_WATCHDOG, false) == true
                if (!stored.running) {
                    if (intent != null) foreground(Role.PARENT, false) // Android insists after startForegroundService
                    return stopped(startId)
                }
                if (stored.role == Role.PARENT && foreground(Role.PARENT, false)) scope.launch {
                    if (monitor == null) {
                        startMonitor(Role.PARENT, resumed = true)
                        Diag.log("resumed, watchdog=$watch")
                        (monitor as? ParentMonitor)?.let { if (watch) it.watchdogFired() else log.add(LogKind.WATCHDOG) }
                    }
                } else if (monitorIsOff()) {
                    askToResume(this, Cause.KILLED, stored.role)
                    return stopped(startId)
                }
            }
        }
        return START_STICKY
    }

    @Volatile private var running = false
    private fun monitorIsOff() = !running

    private fun stopped(startId: Int): Int {
        if (!running) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun foreground(role: Role, visible: Boolean): Boolean {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        val camera = store.data.settings.allowVideo && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (role == Role.BABY && Build.VERSION.SDK_INT >= 30) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (camera) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        return try {
            startForeground(ID_STATUS, statusNotification(role, getString(R.string.status_starting)), types)
            lastStatus = ""
            cameraReady = role == Role.BABY && camera && visible
            true
        } catch (e: RuntimeException) { // SecurityException or ForegroundServiceStartNotAllowedException
            Diag.log("foreground refused: ${e.javaClass.simpleName} ${e.message}")
            false
        }
    }

    // Monitor thread

    private fun startMonitor(role: Role, resumed: Boolean = false) {
        if (monitor != null) return
        Diag.log("start as $role")
        running = true
        lastTick = SystemClock.elapsedRealtime()
        store.update { it.copy(running = true) }
        bootMarker(this).edit().putBoolean(MARK_PARENT, role == Role.PARENT).commit()
        if (role == Role.PARENT) Quiet(this, store).off()
        awake.on()
        val s = openSignaling(role)
        val m = if (role == Role.BABY) BabyMonitor(this, scope, store, s, networks, log, blobs, notifier) { dirty = true }
            else ParentMonitor(this, scope, store, s, log, blobs, notifier, resumed, { networks.online }) { dirty = true }
        monitor = m
        (m as? BabyMonitor)?.visible = visible
        log.add(LogKind.STARTED)
        m.start()
        addPairs()
        dirty = true
    }

    private fun stopMonitor() {
        val m = monitor ?: return
        Diag.log("stop")
        m.stop(byUser = true)
        monitor = null
        running = false
        lastTick = 0
        store.update { it.copy(running = false) }
        bootMarker(this).edit().clear().commit()
        log.add(LogKind.STOPPED)
        home.update(null)
        watchdog.off()
        awake.off()
        discovery.stopSearching()
        val s = signaling
        // Leave a moment for the farewell message.
        farewell = scope.launch {
            delay(300)
            if (monitor == null) store.data.pairs.forEach { s?.remove(it.id) }
            closeSignalingIfUnused()
        }
        showAlarm(emptySet(), emptyList())
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        dirty = true
    }

    private fun openSignaling(role: Role): Signaling {
        signaling?.takeIf { signalingRole == role }?.let { return it }
        signaling?.close()
        if (!networksOn) {
            networks.start(store.data.settings.forceWifi)
            networksOn = true
        }
        val s = Signaling(scope, role, this, networks::openLanSocket, store.data.otherServers)
        signaling = s
        signalingRole = role
        if (role == Role.BABY) {
            val port = s.listen(store.data.lanPort)
            store.update { it.copy(lanPort = port) }
            discovery.announce(port)
        }
        return s
    }

    private fun closeSignalingIfUnused() {
        if (monitor != null || pairing != null) return
        discovery.stopAnnouncing()
        discovery.stopSearching()
        signaling?.close()
        signaling = null
        if (networksOn) networks.stop()
        networksOn = false
        dirty = true
    }

    private fun addPairs() {
        val s = signaling ?: return
        if (monitor == null) return
        for (p in store.data.pairs) if (p.role == signalingRole) add(s, p)
    }

    private fun add(s: Signaling, p: StoredPair) =
        s.add(p.id, PairKeys(Base64.getDecoder().decode(p.key)), p.server, p.relayKey.ifEmpty { null }, p.lan.mapNotNull(::parseHostPort))

    private var ticks = 0
    private var failures = 0

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        ticks++
        pairing?.let {
            val before = it.state
            it.tick()
            if (before != it.state) dirty = true
        }
        val m = monitor
        val parent = m as? ParentMonitor
        try {
            m?.tick(now)
            if (m != null) lastTick = now // otherwise the watchdog starts everything again
        } catch (e: Exception) { // one bad tick must not end the night
            if (failures++ % 100 == 0) Diag.log("tick failed: ${e.stackTraceToString().take(1500)}")
        }
        if (parent != null) {
            if (!store.data.settings.watchdog) watchdog.off() else if (!hangs()) watchdog.feed()
            showAlarm(parent.ringing.map { it.second }.toSet(), parent.ringing.map { (id, reason) -> getString(alarmText(reason, parent.fault(id))) }.distinct())
        }
        if (signalingRole == Role.PARENT && ticks % 8 == 0) {
            val searching = pairing != null || parent?.allConnected == false
            if (searching) {
                discovery.search { found -> signaling?.setDiscovered(found) }
                signaling?.connectLan(replaceSilent = pairing == null)
            } else discovery.stopSearching()
            if (parent != null && ticks % 120 == 0) rememberAddresses()
        }
        if (signalingRole == Role.BABY && ticks % 8 == 0) signaling?.lanPort?.let { port ->
            discovery.beFound(port, pairing != null || (monitor as? BabyMonitor)?.somebodyMissing == true)
        }
        if (ticks % 120 == 0) store.retry()
        home.update(if (monitor != null) state() else null)
        if (monitor != null) updateStatus()
    }

    /** So that the phones find each other again even if discovery is blocked by the router. */
    private fun rememberAddresses() {
        val s = signaling ?: return
        store.update { d ->
            d.copy(pairs = d.pairs.map { p ->
                val lan = s.lanAddresses(p.id).mapNotNull { a -> a.address?.hostAddress?.let { if (':' in it) "[$it]:${a.port}" else "$it:${a.port}" } }
                if (lan.isEmpty() || lan.toSet() == p.lan.toSet()) p else p.copy(lan = lan.takeLast(4))
            })
        }
    }

    private fun onNetworkChange() {
        signaling?.onNetworkChange()
        monitor?.onNetworkChange(SystemClock.elapsedRealtime())
        if (signalingRole == Role.BABY) signaling?.lanPort?.let(discovery::announce)
        else if (signalingRole == Role.PARENT) discovery.stopSearching() // the next tick starts it again
        dirty = true
    }

    private fun handle(command: Command) {
        dirty = true
        val parent = monitor as? ParentMonitor
        when (command) {
            is Command.SetRole -> if (monitor == null) {
                endPairing()
                Quiet(this, store).off()
                bootMarker(this).edit().clear().commit()
                store.update { it.copy(role = command.role, running = false) }
            }
            Command.Opened -> if (monitor == null) Quiet(this, store).off()
            Command.Stop -> stopMonitor()
            Command.Silence -> parent?.silence()
            is Command.Save -> {
                val s = command.settings.copy(relayKey = command.settings.relayKey.trim())
                val newKey = s.relayKey != store.data.settings.relayKey
                store.update { it.copy(settings = s.copy(warnSeconds = s.warnSeconds.coerceIn(5, 60),
                    alarmVolume = s.alarmVolume.coerceIn(10, 100), alarmSeconds = s.alarmSeconds.coerceIn(maxOf(15, s.warnSeconds), 300))) }
                if (newKey) useRelayKey()
                upgradeCameraIfReady()
                monitor?.onSettings(store.data.settings)
            }
            Command.CreateInvite -> pair(Role.BABY) { s ->
                Pairing.asBaby(s, store.data.settings, LanAddress.own(), s.lanPort ?: 0, MAX_PAIRS - store.data.pairs.count { it.role == Role.BABY && !it.viewer }, ::onPaired)
            }
            is Command.JoinInvite -> {
                val viewer = store.data.role == Role.BABY // a browser shows its code to the baby phone
                val invite = if (viewer) Invite.decode(command.code, Invite.WATCH) else Invite.decode(command.code)
                val problem = when {
                    invite == null -> PairingPhase.INVALID
                    invite.pk.isEmpty() -> PairingPhase.OUTDATED
                    System.currentTimeMillis() / 1000 > invite.exp + 60 -> PairingPhase.EXPIRED
                    else -> null
                }
                if (problem != null) {
                    endPairing()
                    pairingError = PairingState(problem)
                } else if (viewer) pair(Role.BABY, viewer = true) { s -> Pairing.asBabyForViewer(s, store.data.settings, invite!!, ::onPaired) }
                else pair(Role.PARENT) { s -> Pairing.asParent(s, store.data.settings, invite!!, ::onPaired) }
            }
            is Command.AnswerPairing -> pairing?.answer(command.accept)
            Command.EndPairing -> endPairing()
            is Command.RemovePair -> {
                store.update { d -> d.copy(pairs = d.pairs.filter { it.id != command.id }) }
                signaling?.remove(command.id)
                monitor?.onPairsChanged()
            }
            is Command.RenamePair -> store.update { d ->
                d.copy(pairs = d.pairs.map { if (it.id == command.id) it.copy(name = command.name.trim().take(40).ifEmpty { it.name }, ownProfile = true) else it })
            }
            is Command.SetWant -> parent?.setWant(command.id, command.want) ?: store.update { d ->
                d.copy(pairs = d.pairs.map { if (it.id == command.id) it.copy(want = command.want) else it })
            }
            is Command.Talk -> parent?.talk(command.id, command.on)
            is Command.Sound -> parent?.sound(command.id, command.on, command.name, command.volume, command.minutes, command.file, command.link)
            is Command.SendFile -> parent?.sendFile(command.id, Uri.parse(command.uri), command.name)
            is Command.DeleteFile -> parent?.deleteFile(command.id, command.file)
            is Command.SetProfile -> {
                val name = command.name.trim().take(40)
                if (command.id == null) store.update { it.copy(settings = it.settings.copy(babyName = name, babySymbol = command.symbol, babyPhoto = command.photo)) }
                else store.update { d -> d.copy(pairs = d.pairs.map {
                    if (it.id == command.id) it.copy(name = name.ifEmpty { it.name }, symbol = command.symbol, photo = command.photo, ownProfile = true) else it }) }
                monitor?.onSettings(store.data.settings)
            }
            is Command.TestReach -> notifier.send(store.data.settings.reach, getString(R.string.reach_test_text, store.data.settings.deviceName), 0, command.channel,
                quietly = store.data.role == Role.BABY) { dirty = true }
            is Command.Pause -> parent?.pause(command.id, command.on)
            is Command.Light -> parent?.light(command.id, command.percent, command.minutes)
            is Command.Visible -> {
                visible = command.on
                if (command.on) {
                    upgradeCameraIfReady()
                    if (cameraReady) monitor?.onSettings(store.data.settings)
                }
            }
            Command.TestHome -> home.test()
            is Command.TestAlarm -> parent?.testAlarm(command.on) ?: testAlarm(command.on)
        }
    }

    private var testPlayer: AlarmPlayer? = null

    private fun testAlarm(on: Boolean) {
        testPlayer?.stop()
        if (!on) return
        val player = AlarmPlayer(this)
        testPlayer = player
        player.play(AlarmPlayer.Tone.ALARM, store.data.settings, gradually = false)
        scope.launch { delay(5000); player.stop() }
    }

    private fun pair(role: Role, viewer: Boolean = false, create: (Signaling) -> Pairing) {
        endPairing()
        if (monitor != null && signalingRole != role) return
        if (store.data.pairs.count { it.role == role && it.viewer == viewer } >= if (viewer) MAX_VIEWERS else MAX_PAIRS) {
            pairingError = PairingState(PairingPhase.FULL)
            return
        }
        pairing = create(openSignaling(role))
    }

    private fun endPairing() {
        pairingError = null
        pairing?.close()
        pairing = null
        if (farewell?.isActive != true) closeSignalingIfUnused() // otherwise that follows in a moment
    }

    /**
     * The key from the settings also counts for phones that are already paired.
     * It must never go to a server that it was not meant for.
     */
    private fun useRelayKey() {
        relayKeyRejected = false
        val key = store.data.settings.relayKey
        val role = store.data.role ?: return
        val own = store.data.pairs.filter { it.role == role && it.server.isNotEmpty() }
        // On a parent phone the baby phone decides about the server.
        val server = own.map { it.server }.distinct().singleOrNull()?.takeIf { role == Role.PARENT } ?: store.data.settings.server
        val ids = own.filter { it.server == server }.map { it.id }.toSet()
        store.update { d -> d.copy(pairs = d.pairs.map { if (it.id in ids) it.copy(relayKey = key) else it }) }
        if (monitor != null) ids.forEach { signaling?.setRelayKey(it, key.ifEmpty { null }) }
    }

    private fun onPaired(new: StoredPair) {
        val s = store.data.settings
        val pair = if (new.relayKey.isEmpty() && new.server.isNotEmpty() && new.server == s.server) new.copy(relayKey = s.relayKey) else new
        store.update { d -> d.copy(pairs = d.pairs.filter { it.id != pair.id } + pair) }
        log.add(LogKind.PAIRED, pair.name)
        if (monitor != null) signaling?.let { add(it, pair) }
        monitor?.onPairsChanged()
        dirty = true
    }

    // Signaling.Listener

    override fun onSignal(id: String, signal: Signal) {
        dirty = true
        if (id == Pairing.ID) pairing?.onSignal(signal) else monitor?.onSignal(id, signal)
    }

    override fun onReachable(id: String) {
        dirty = true
        if (id == Pairing.ID) pairing?.onReachable() else monitor?.onReachable(id)
    }

    override fun onStateChanged() {
        dirty = true
        monitor?.onIceServers()
    }

    override fun onOtherServers(url: String, others: List<String>) {
        Diag.log("${others.size} other servers")
        store.update { it.copy(otherServers = it.otherServers + (url to others)) }
    }

    private fun upgradeCameraIfReady() {
        if (monitor is BabyMonitor && !cameraReady && visible && store.data.settings.allowVideo &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            if (foreground(Role.BABY, true)) updateStatus()
        }
    }

    override fun onServerError(url: String, code: String, id: String?) {
        Diag.log("server says: $code")
        if (code == "bad-relay-key") relayKeyRejected = true
        if (code == "replaced" && id == Pairing.ID) pairing?.onReplaced()
        dirty = true
    }

    // User interface

    private fun state(): UiState {
        val d = store.data
        val s = signaling
        val own = d.pairs.filter { it.role == d.role && it.server.isNotEmpty() }
        val base = UiState(
            loaded = true, role = d.role, running = monitor != null, settings = d.settings,
            pairs = d.pairs.map { PairInfo(it.id, it.name, it.role, it.server, it.relayKey.isNotEmpty(), it.want, it.symbol, it.photo, it.viewer) },
            reached = notifier.results, homeBroker = home.broker, homeWebhook = home.webhook,
            pairing = pairing?.state ?: pairingError, relayKeyRejected = relayKeyRejected && own.none { s?.keyAccepted(it.id) == true },
            serverConnected = if (s != null && monitor != null) own
                .takeIf { it.isNotEmpty() }?.all { s.serverConnected(it.id) } else null,
            relayAvailable = own.any { s?.hasRelay(it.id) == true },
            relayPaused = own.any { s?.relayPaused(it.id) == true },
            relayMissing = !relayKeyRejected && own.any { it.relayKey.isNotEmpty() && s?.relayOffered(it.id) == false },
        )
        return monitor?.fill(base) ?: base
    }

    private fun publish() {
        if (!dirty) return
        dirty = false
        val json = AppJson.encodeToString(UiState.serializer(), state())
        if (json == lastJson) return
        lastJson = json
        synchronized(listeners) {
            val n = listeners.beginBroadcast()
            for (i in 0 until n) try { listeners.getBroadcastItem(i).onState(json) } catch (_: RemoteException) { }
            listeners.finishBroadcast()
        }
    }

    private val binder = object : IMonitor.Stub() {
        override fun register(listener: IMonitorListener) {
            listeners.register(listener)
            scope.launch { lastJson = ""; dirty = true; publish() }
        }

        override fun unregister(listener: IMonitorListener) { listeners.unregister(listener) }

        override fun command(json: String) {
            val command = AppJson.decodeFromString(Command.serializer(), json)
            scope.launch { handle(command); publish() }
        }

        override fun readLog(): String = AppJson.encodeToString(ListSerializer(LogEntry.serializer()), log.latest())

        override fun setVideoSurface(pairId: String, surface: Surface?) {
            (monitor as? ParentMonitor)?.setSurface(pairId, surface)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        Diag.log("service destroyed")
        val done = java.util.concurrent.CountDownLatch(1)
        Handler(thread.looper).post {
            pairing?.close(); pairing = null
            monitor?.stop(); monitor = null
            closeSignalingIfUnused()
            awake.off()
            done.countDown()
        }
        done.await(3, java.util.concurrent.TimeUnit.SECONDS)
        scope.cancel()
        thread.quitSafely()
        listeners.kill()
        super.onDestroy()
    }

    // Notifications

    private fun updateStatus() {
        val role = signalingRole ?: return
        val state = state()
        val text = if (role == Role.BABY) {
            when {
                !state.micOk -> getString(R.string.status_mic_failed)
                state.alone -> getString(R.string.status_baby_alone)
                state.listeners.none { !it.viewer } -> getString(R.string.status_baby_waiting)
                else -> getString(R.string.status_baby_listening, state.listeners.filter { !it.viewer }.joinToString { it.name })
            }
        } else when {
            state.babies.isEmpty() -> getString(R.string.status_no_pairs)
            else -> state.babies.joinToString { b ->
                b.name + ": " + getString(if (b.stopped) R.string.baby_stopped else when (b.health) {
                    LinkHealth.OK -> R.string.health_ok
                    LinkHealth.WAITING -> R.string.health_waiting
                    LinkHealth.WARNING -> R.string.health_warning
                    LinkHealth.LOST -> R.string.health_lost
                })
            }
        }
        if (text == lastStatus) return
        lastStatus = text
        getSystemService(NotificationManager::class.java).notify(ID_STATUS, statusNotification(role, text))
    }

    private fun statusNotification(role: Role, text: String): Notification =
        Notification.Builder(this, CHANNEL_STATUS).setSmallIcon(R.drawable.ic_status)
            .setContentTitle(getString(if (role == Role.BABY) R.string.status_title_baby else R.string.status_title_parent))
            .setContentText(text).setOngoing(true).setContentIntent(openApp(this)).setCategory(Notification.CATEGORY_SERVICE)
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()

    private fun showAlarm(reasons: Set<AlarmReason>, texts: List<String>) {
        if (reasons == alarmShown && texts == alarmTexts) return
        val known = reasons == alarmShown // only the text is better now
        alarmShown = reasons
        alarmTexts = texts
        val manager = getSystemService(NotificationManager::class.java)
        if (reasons.isEmpty()) return manager.cancel(ID_ALARM)
        val screen = PendingIntent.getActivity(this, 2, Intent(this, AlarmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        val silence = PendingIntent.getService(this, 3, Intent(this, MonitorService::class.java).setAction(ACTION_SILENCE), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(ID_ALARM, Notification.Builder(this, CHANNEL_ALARM).setSmallIcon(R.drawable.ic_status)
            .setContentTitle(getString(R.string.alarm_title)).setContentText(texts.joinToString()).setOnlyAlertOnce(known)
            .setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PUBLIC).setOngoing(true)
            .setContentIntent(screen)
            // Small things do not light up a dark bedroom.
            .apply { if (reasons.any { it.urgent || it == AlarmReason.NOISE || it == AlarmReason.MOTION || it == AlarmReason.DISTURBED }) setFullScreenIntent(screen, true) }
            .addAction(Notification.Action.Builder(null, getString(R.string.silence), silence).build()).build())
    }

    companion object {
        const val ACTION_START = "start"
        private const val ACTION_SILENCE = "silence"
        private const val ACTION_RESUME = "resume"
        private const val EXTRA_WATCHDOG = "watchdog"
        const val MAX_PAIRS = 4
        /** Every picture is encoded separately. */
        const val MAX_VIEWERS = 2
        const val MAX_SOUND = 300_000_000L
        const val MAX_SOUNDS = 30
        const val MAX_PHOTO = 300_000L

        /** Sounds and photos. Both processes use them. */
        fun blobs(context: Context) = Blobs(java.io.File(context.filesDir, "blobs"))
        private const val CHANNEL_STATUS = "status"
        private const val CHANNEL_ALARM = "alarm"
        // Android remembers the sound of a channel forever, so a new sound needs a new name.
        private const val CHANNEL_RESUME_PARENT = "resume-parent"
        private const val CHANNEL_RESUME_BABY = "resume-baby-dark"
        private const val MARK_PARENT = "parent"
        private const val ID_STATUS = 1
        private const val ID_ALARM = 2
        private const val ID_RESUME = 3

        /** The service was started from the visible app and may therefore use the camera later. */
        @Volatile var cameraReady = false

        @Volatile private var lastTick = 0L

        /** Monitoring should be running in this process, but nothing happens any more. */
        fun hangs(): Boolean = lastTick.let { it != 0L && SystemClock.elapsedRealtime() - it > 30_000 }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, MonitorService::class.java).setAction(ACTION_START))
        }

        private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)

        /** Continues monitoring if it was running. The microphone can only be started by the user, playback alone. */
        fun resume(context: Context, cause: Cause) {
            createChannels(context)
            // For example "the phone has booted", which can arrive minutes late.
            if (lastTick != 0L && cause != Cause.WATCHDOG) return
            val store = Store(context)
            val stored = store.data
            if (store.unreadable) return askToResume(context, cause, Role.PARENT)
            if (!stored.running) return
            if (stored.role == Role.PARENT && cause != Cause.BOOT) try {
                context.startForegroundService(Intent(context, MonitorService::class.java).setAction(ACTION_RESUME)
                    .putExtra(EXTRA_WATCHDOG, cause == Cause.WATCHDOG))
                return
            } catch (e: IllegalStateException) { // not allowed from the background
                Diag.log("cannot resume: ${e.message}")
            }
            askToResume(context, cause, stored.role)
        }

        /** Readable before the phone is unlocked for the first time. Holds only whether this phone was watching as a parent phone. */
        private fun bootMarker(context: Context) = context.createDeviceProtectedStorageContext().getSharedPreferences("boot", Context.MODE_PRIVATE)

        /** The phone has restarted by itself at night. Until somebody unlocks it, this app can do nothing but call for that. */
        fun remindLocked(context: Context) {
            if (!bootMarker(context).getBoolean(MARK_PARENT, false)) return
            createChannels(context)
            askToResume(context, Cause.BOOT, Role.PARENT)
        }

        /** The parent phone rings until somebody looks. The baby phone stays silent and dark: the parent phone tells the parents. */
        private fun askToResume(context: Context, cause: Cause, role: Role?) {
            Diag.log("asking the user to resume after $cause")
            val open = PendingIntent.getActivity(context, 4, Intent()
                .setClassName(context, MainActivity.RESUME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
            context.getSystemService(NotificationManager::class.java).notify(ID_RESUME,
                Notification.Builder(context, if (role == Role.BABY) CHANNEL_RESUME_BABY else CHANNEL_RESUME_PARENT).setSmallIcon(R.drawable.ic_status)
                    .setContentTitle(context.getString(R.string.resume_title)).setContentText(context.getString(R.string.resume_text))
                    .setCategory(if (role == Role.BABY) Notification.CATEGORY_STATUS else Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(open).setAutoCancel(true)
                    .setOnlyAlertOnce(cause == Cause.BOOT) // it rings already since before the phone was unlocked
                    .apply { if (role != Role.BABY) setFullScreenIntent(open, true) }
                    .build().apply { if (role != Role.BABY) flags = flags or Notification.FLAG_INSISTENT })
        }

        fun createChannels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_STATUS, context.getString(R.string.channel_status), NotificationManager.IMPORTANCE_LOW))
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ALARM, context.getString(R.string.channel_alarm), NotificationManager.IMPORTANCE_HIGH)
                .apply { setSound(null, null); enableVibration(false) }) // AlarmPlayer does this
            manager.deleteNotificationChannel("resume")
            manager.deleteNotificationChannel("resume-baby") // was able to light up the screen
            val chime = Uri.parse("android.resource://${context.packageName}/raw/${context.resources.getResourceEntryName(R.raw.chime)}")
            manager.createNotificationChannel(NotificationChannel(CHANNEL_RESUME_PARENT, context.getString(R.string.channel_resume), NotificationManager.IMPORTANCE_HIGH)
                .apply { setSound(chime, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()); enableVibration(true) })
            manager.createNotificationChannel(NotificationChannel(CHANNEL_RESUME_BABY, context.getString(R.string.channel_resume_baby), NotificationManager.IMPORTANCE_LOW)
                .apply { setSound(null, null); enableVibration(false) })
        }

        /** Null: nothing is known, and the usual text has to do. */
        fun faultText(fault: Fault?): Int? = when (fault) {
            Fault.HERE -> R.string.fault_here
            Fault.THERE -> R.string.fault_there
            Fault.BETWEEN -> R.string.fault_between
            Fault.UNKNOWN, null -> null
        }

        fun alarmText(reason: AlarmReason, fault: Fault? = null): Int = when (reason) {
            AlarmReason.CONNECTION -> faultText(fault) ?: R.string.alarm_connection
            AlarmReason.NOT_CONNECTED -> faultText(fault) ?: R.string.alarm_not_connected
            AlarmReason.STOPPED -> R.string.baby_stopped
            AlarmReason.MICROPHONE -> R.string.alarm_microphone
            AlarmReason.PLAYBACK -> R.string.alarm_playback
            AlarmReason.MUTED -> R.string.alarm_muted
            AlarmReason.OUTPUT -> R.string.alarm_output
            AlarmReason.DISTURBED -> R.string.alarm_disturbed
            AlarmReason.NOISE -> R.string.alarm_noise
            AlarmReason.MOTION -> R.string.alarm_motion
            AlarmReason.BABY_BATTERY -> R.string.alarm_baby_battery
            AlarmReason.BABY_UNPLUGGED -> R.string.alarm_baby_unplugged
            AlarmReason.BABY_HOT -> R.string.alarm_baby_hot
            AlarmReason.PARENT_BATTERY -> R.string.alarm_parent_battery
            AlarmReason.WATCHDOG -> R.string.alarm_watchdog
        }
    }
}
