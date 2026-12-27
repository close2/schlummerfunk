import Foundation
import WebRTC

/** What both roles have in common for the engine. Everything runs on the main queue. */
protocol Monitor: AnyObject {
    func start()
    /** [byUser]: on purpose, so nobody needs to be alarmed. */
    func stop(byUser: Bool)
    /** Twice per second. */
    func tick(_ now: Int64)
    func onSignal(id: String, signal: Signal)
    func onReachable(id: String)
    func onNetworkChange(_ now: Int64)
    func onSettings()
    func onPairsChanged()
    /** The server has sent other addresses for STUN and relay. */
    func onIceServers()
    /** A phone call or the like has ended, or the app has come to the screen or left it. */
    func onAudioRestored()
    func fill(_ state: inout UiState)
}

/** Nil: nothing is known, and the usual text has to do. */
func faultText(_ fault: Fault) -> String? {
    switch fault {
    case .here: return L("fault_here")
    case .there: return L("fault_there")
    case .between: return L("fault_between")
    case .unknown: return nil
    }
}

func alarmText(_ reason: AlarmReason, _ fault: Fault = .unknown) -> String {
    switch reason {
    case .connection: return faultText(fault) ?? L("alarm_connection")
    case .notConnected: return faultText(fault) ?? L("alarm_not_connected")
    case .stopped: return L("baby_stopped")
    case .microphone: return L("alarm_microphone")
    case .playback: return L("alarm_playback")
    case .muted: return L("alarm_muted")
    case .output: return L("alarm_output")
    case .disturbed: return L("alarm_disturbed")
    case .noise: return L("alarm_noise")
    case .motion: return L("alarm_motion")
    case .babyBattery: return L("alarm_baby_battery")
    case .babyUnplugged: return L("alarm_baby_unplugged")
    case .babyHot: return L("alarm_baby_hot")
    case .parentBattery: return L("alarm_parent_battery")
    case .watchdog: return L("alarm_watchdog")
    }
}

/** The phone in the child's room. */
final class BabyMonitor: Monitor, SessionListener {
    private final class Listener {
        let pair: StoredPair
        let session: Session
        let createdAt: Int64
        var files: FileReceiver?
        var sharedKey: String?
        var lastHeard: Int64
        var remote: RTCAudioTrack?
        var want = Want()
        var talking = false
        var announced = false
        var watching = false
        var route = Route.none
        var relayUrl: String?
        var picture: Bool { want.video && session.videoLimit != 0 }

        init(pair: StoredPair, session: Session, createdAt: Int64) {
            self.pair = pair
            self.session = session
            self.createdAt = createdAt
            lastHeard = createdAt
        }
    }

    /** Below the most sensitive setting of the parent phone nothing needs to be recognised. */
    private static let audibleDb: Float = -66

    private let queue = DispatchQueue.main
    private let store: Store
    private let signaling: Signaling
    private let log: EventLog
    private let blobs: Blobs
    private let notifier: Notifier
    private let changed: () -> Void

    private let mic = MicMeter()
    private let recognizer = SoundRecognizer()
    private var lastAudible: Int64 = 0
    private lazy var sound = SoundPlayer { [weak self] in
        guard let s = self else { return }
        s.log.add(.soundFailed)
        s.sessions.forEach { $0.session.send(Ctl(k: Ctl.event, name: "soundFailed")) }
        s.changed()
    }

    // Without a parent phone this phone listens itself, and writes to somebody.
    private var ownMicrophone: OwnMicrophone?
    private var ownMicrophoneAt: Int64 = 0
    private let ownHeardAt = Moment()
    private var parentSeen = monotonicMs()
    private var alone = false
    private let noise = NoiseAlert()
    private let floor = SoundFloor()
    private let filter = NoiseFilter()
    private let escalation = Escalation()
    private let ownBattery = BatteryWatch()
    private var sessions: [Listener] = []
    /** Asked for by a parent phone that seems to be connected already. They replace the old session only when it has answered:
     *  the request alone could be an old one that somebody has recorded. */
    private var candidates: [String: Listener] = [:]
    /** A browser may watch, but does not replace a parent phone: it never rings. */
    private var parentConnected: Bool { !served.isEmpty || sessions.contains { !$0.pair.viewer && $0.session.connected } }
    /** Parent phones that WebRTC does not reach get the sound through the server or the local network. */
    private var backups: [String: BackupSender] = [:]
    private var served: Set<String> = []
    private let encoder = BackupEncoder()
    /** The last second. */
    private var recentLevels: [Live] = []
    /** Parents choose the camera, also for browsers. */
    private var chosen = Want()
    private var rtc: Rtc?
    private var audioSource: RTCAudioSource?
    private var audioTrack: RTCAudioTrack?
    private var videoSource: RTCVideoSource?
    private var videoTrack: RTCVideoTrack?
    private var camera: Camera?
    private var cameraConfig: CameraConfig?
    private var cameraBlockedUntil: Int64 = 0
    private var power = Power(percent: nil, charging: true, hot: false)
    private var level = SILENCE_DB
    private var ticks = 0
    private var beat = 0
    private var lastRebuild: Int64 = 0
    private var micWasOk = true
    private let motion = MotionDetector()
    private let motionSink = MotionSink()
    private var motionLevel = 0
    private var movedAt: Int64 = 0
    /** Night light: percent, and when it goes off by itself. */
    private var light = 0
    private var lightUntil: Int64 = 0
    /** The app is on the screen. Only then an iPhone lets it use the camera, and only then there can be a light. */
    var visible = true { didSet { if visible != oldValue { onSettings() } } }

    /** WebRTC has handed over what the microphone hears. Until then nobody can tell whether it is dead. */
    private var tapWorks = false

    private var settings: Settings { store.data.settings }
    private var videoAllowed: Bool { settings.allowVideo && Permissions.camera && visible }

    init(store: Store, signaling: Signaling, log: EventLog, blobs: Blobs, notifier: Notifier, changed: @escaping () -> Void) {
        self.store = store
        self.signaling = signaling
        self.log = log
        self.blobs = blobs
        self.notifier = notifier
        self.changed = changed
        motionSink.onImage = { [weak self] image in
            DispatchQueue.main.async {
                guard let s = self, s.motionLevel > 0, s.motion.onImage(monotonicMs(), luma: image, level: s.motionLevel) else { return }
                s.log.add(.motion)
                s.movedAt = wallClockMs()
                s.sessions.filter { $0.want.motion }.forEach { $0.session.send(Ctl(k: Ctl.event, name: "motion")) }
            }
        }
    }

    func start() { build() }

    private func heard(_ samples: UnsafeBufferPointer<Float>, _ rate: Int, own: Bool) {
        // For a moment both can record, and mixed up they would be noise.
        let now = monotonicMs()
        if own { ownHeardAt.set(now) } else if now - ownHeardAt.get() < 500 { return }
        encoder.onSamples(samples, sampleRate: rate)
        mic.onSamples(samples, sampleRate: rate, channels: 1)
        recognizer.onSamples(samples, sampleRate: rate)
    }

    private func build() {
        mic.reset()
        let r = Rtc(role: .baby, onPlayed: { _, _ in }, onSamples: { [weak self] samples, rate in
            self?.tapWorks = true
            self?.heard(samples, rate, own: false)
        })
        rtc = r
        let source = r.factory.audioSource(with: Rtc.babyAudioConstraints())
        audioSource = source
        audioTrack = r.factory.audioTrack(with: source, trackId: "sound")
    }

    private func tearDown() {
        Array(candidates.keys).forEach(dropCandidate)
        sessions.map { $0.pair.id }.forEach { drop($0, "stopped") }
        releaseCamera()
        audioTrack = nil
        audioSource = nil
        rtc?.dispose()
        rtc = nil
    }

    func stop(byUser: Bool) {
        for l in sessions {
            var bye = Signal.make(Signal.bye, sid: l.session.sid, to: l.session.peerSid)
            if byUser { bye.why = Signal.byUser }
            l.session.send(bye)
        }
        tearDown()
        sound.stop()
        ownMicrophone?.stop()
        ownMicrophone = nil
        encoder.stop()
        recognizer.close()
    }

    private func listener(_ id: String) -> Listener? { sessions.first { $0.pair.id == id } }

    private func drop(_ id: String, _ why: String) {
        guard let i = sessions.firstIndex(where: { $0.pair.id == id }) else { return }
        let l = sessions.remove(at: i)
        Diag.log("session with parent closed: \(why)")
        if l.announced && !served.contains(id) { log.add(.left, l.pair.name) }
        l.files?.close()
        l.session.close()
        onTalking()
        applyWants()
        changed()
    }

    private func dropCandidate(_ id: String) { candidates.removeValue(forKey: id)?.session.close() }

    /** A relay for everybody may be too busy for pictures. */
    private func limitVideo() {
        var switched = false
        for l in sessions {
            let limit = l.route == .relay ? signaling.videoLimit(l.pair.id, relayUrl: l.relayUrl) : nil
            if limit == l.session.videoLimit { continue }
            Diag.log("relay limits the picture to \(limit.map(String.init) ?? "-") kbit/s")
            let before = l.picture
            l.session.videoLimit = limit
            if l.picture != before { switched = true }
        }
        if switched { applyWants() }
    }

    func onIceServers() {
        limitVideo()
        for l in sessions + Array(candidates.values) { l.session.setServers(signaling.iceServers(l.pair.id)) }
        for l in sessions where l.session.controlOpen && workingRelayKey(l) != l.sharedKey { sendCaps(l) }
    }

    /** Only a key that the server accepts is passed on. */
    private func workingRelayKey(_ l: Listener) -> String? {
        guard let key = store.data.pairs.first(where: { $0.id == l.pair.id })?.relayKey, !key.isEmpty, signaling.keyAccepted(l.pair.id) else { return nil }
        return key
    }

    func onSignal(id: String, signal: Signal) {
        guard let pair = store.data.pairs.first(where: { $0.id == id }) else { return }
        if signal.k == Signal.ask { return onAsk(pair, signal) }
        let candidate = candidates[id].flatMap { $0.session.peerSid == signal.sid ? $0 : nil }
        let current = candidate ?? listener(id)
        if signal.k == Signal.hello {
            guard let r = rtc, let microphone = audioTrack else { return }
            if !signal.compatible {
                signaling.send(id, Signal(k: Signal.offer, v: 1, min: 1, sid: "outdated", to: signal.sid)) // tells the parent phone its problem
                return
            }
            if let c = current, c.session.peerSid == signal.sid { return c.session.repeatOffer() }
            dropCandidate(id)
            let now = monotonicMs()
            guard let session = Session(queue: queue, rtc: r, role: .baby, sid: Crypto.randomId(), deviceName: settings.deviceName,
                servers: signaling.iceServers(id), listener: self) else { return Diag.log("no peer connection") }
            let l = Listener(pair: pair, session: session, createdAt: now)
            l.files = FileReceiver(blobs: blobs, answer: { [weak session] in session?.send($0) },
                accept: { [weak self] m in m.kind == FileMessage.sound && m.size <= Limits.maxSound && (self?.store.data.files.count ?? Limits.maxSounds) < Limits.maxSounds },
                done: { [weak self] m in
                    guard let s = self else { return }
                    let name = (m.name as NSString).deletingPathExtension
                    s.store.update { d in d.files = d.files.filter { $0.id != m.id } + [SoundFile(id: m.id, name: name.isEmpty ? "?" : name)] }
                    s.sessions.forEach(s.sendCaps)
                })
            if listener(id) != nil { candidates[id] = l } else { sessions.append(l) }
            session.startAsBaby(peerSid: signal.sid, microphone: microphone)
            changed()
            return
        }
        if signal.k == Signal.restart && signal.sid != current?.session.peerSid {
            // From before a restart of this app: a new session is faster than a repair.
            signaling.send(id, Signal.make(Signal.bye, sid: Crypto.randomId(), to: signal.sid))
            return
        }
        guard let c = current, signal.sid == c.session.peerSid, signal.to == c.session.sid else { return }
        if signal.k == Signal.answer && candidates[id] === c { // knows our session, so it is the parent phone of right now
            candidates.removeValue(forKey: id)
            drop(id, "replaced")
            sessions.append(c)
        }
        c.session.onSignal(signal)
    }

    private func onAsk(_ pair: StoredPair, _ signal: Signal) {
        if pair.viewer || !signal.compatible { return }
        let now = monotonicMs()
        let sender = backups[pair.id] ?? BackupSender()
        backups[pair.id] = sender
        switch sender.onAsk(now, signal) {
        case .none: break
        case .greeting: signaling.send(pair.id, sender.greeting(signal))
        case .sound: checkBackups(now)
        }
    }

    private func checkBackups(_ now: Int64) {
        let new = Set(backups.filter { $0.value.active(now) }.keys)
        if new == served { return }
        func name(_ id: String) -> String { store.data.pairs.first { $0.id == id }?.name ?? "" }
        // Changing between WebRTC and the emergency path is neither coming nor going.
        func elsewhere(_ id: String) -> Bool { sessions.contains { $0.pair.id == id && $0.announced } }
        for id in new.subtracting(served) where !elsewhere(id) { log.add(.listening, name(id)) }
        for id in served.subtracting(new) where !elsewhere(id) { log.add(.left, name(id)) }
        Diag.log("emergency path for \(new.count) phones")
        if served.isEmpty { recentLevels = [] }
        served = new
        if new.isEmpty { encoder.stop() } else { encoder.start() }
        changed()
    }

    /** Once per second: what has happened since the last time. */
    private func sendBackups(_ now: Int64) {
        checkBackups(now)
        if served.isEmpty { return }
        let live = [heartbeat(mic.status())] + recentLevels
        let sound = encoder.take()
        for id in served { if let s = backups[id] { signaling.send(id, s.sound(now, live, sound.packets, adpcm: sound.adpcm)) } }
    }

    private func heartbeat(_ status: MicMeter.Status) -> Live {
        Live(k: Live.heartbeat, n: beat, bat: power.percent, chg: power.charging, hot: power.hot, mic: micWasOk ? "ok" : status.rawValue,
            video: cameraConfig != nil, sound: sound.on, lit: light, vis: visible)
    }

    func onReachable(id: String) {} // the parent phone starts
    func onNetworkChange(_ now: Int64) {}

    func onSettings() {
        applyWants()
        sessions.forEach(sendCaps)
    }

    func onPairsChanged() {
        backups = backups.filter { b in store.data.pairs.contains { $0.id == b.key } }
        checkBackups(monotonicMs())
        for id in sessions.map({ $0.pair.id }) where !store.data.pairs.contains(where: { $0.id == id }) {
            dropCandidate(id)
            drop(id, "removed")
        }
    }

    func onAudioRestored() {
        mic.reset()
        sound.resume()
        ownMicrophone?.stop() // the next tick starts it again
        ownMicrophone = nil
    }

    func tick(_ now: Int64) {
        ticks += 1
        if ticks % 4 == 0 {
            power = readPower()
            beat += 1
            let status = mic.status()
            let connected = sessions.contains { $0.session.connected }
            // After a failure it must have delivered something before it counts as repaired.
            let unknown = ownMicrophone == nil && (!connected || !tapWorks)
            let ok = unknown ? micWasOk : status == .ok && (micWasOk || mic.proven)
            if ok != micWasOk {
                micWasOk = ok
                if !ok { log.add(.micFailed, detail: status.rawValue) }
                changed()
            }
            limitVideo() // first, because it can switch off the camera
            var message = heartbeat(status)
            for l in sessions {
                message.lim = l.session.videoLimit
                l.session.send(message)
                l.session.stats { [weak self, weak l] s in
                    guard let l = l else { return }
                    l.relayUrl = s.relayUrl
                    if l.route != s.route { l.route = s.route; self?.changed() }
                }
            }
            if power.hot && cameraConfig != nil {
                log.add(.hot)
                applyWants()
                sessions.forEach { $0.session.send(Ctl(k: Ctl.event, name: "videoOff")) }
            }
            // The system has muted the microphone, for example for a phone call, or its audio service has crashed.
            if !unknown && !ok && status != .ok && (lastRebuild == 0 || now - lastRebuild > (status == .dead ? 60_000 : 300_000)) {
                Diag.log("microphone is \(status.rawValue), starting audio again")
                lastRebuild = now
                ownMicrophone?.stop() // the next tick starts it again
                ownMicrophone = nil
                tearDown()
                build()
            }
            if cameraConfig != nil && now - motionSink.seen.get() > 20_000 {
                Diag.log("the camera delivers nothing, starting it again")
                cameraBlockedUntil = now + 2_000
                applyWants()
            }
            if light > 0 && lightUntil > 0 && lightUntil <= now { light = 0; changed() }
            if cameraConfig == nil && cameraBlockedUntil > 0 && cameraBlockedUntil <= now { cameraBlockedUntil = 0; applyWants() }
        }
        for l in sessions where now - l.lastHeard > (l.session.connected ? 45_000 : 60_000) { drop(l.pair.id, "silent") }
        for (id, l) in candidates where now - l.createdAt > 30_000 { dropCandidate(id) }
        if sound.tick(now) { changed() }
        watchAlone(now)
    }

    private func watchAlone(_ now: Int64) {
        let reach = settings.reach
        let connected = parentConnected
        if connected { parentSeen = now }
        let unpaired = !store.data.pairs.contains { $0.role == .baby && !$0.viewer }
        let recording = sessions.contains { $0.session.connected } // also for a browser, and then we hear the same

        // Always while nobody is connected: an open microphone is also what keeps the app running behind the lock screen.
        if !recording && ownMicrophone == nil && now - ownMicrophoneAt > 3_000 && Permissions.microphone {
            ownMicrophoneAt = now
            mic.reset()
            let own = OwnMicrophone { [weak self] samples, rate in self?.heard(samples, rate, own: true) }
            if own.running { ownMicrophone = own }
        } else if recording, let own = ownMicrophone {
            own.stop()
            ownMicrophone = nil
            mic.reset()
        }

        let listen = reach.ready && !connected && (unpaired || now - parentSeen > 5_000)
        let delay = Int64(reach.delayMinutes) * 60_000
        let before = alone
        alone = listen && (unpaired || now - parentSeen >= delay)
        if alone != before { changed() }
        let reason: AlarmReason? = !alone ? nil : noise.active ? .noise : !micWasOk ? .microphone : nil
        // The noise itself has lasted a while already, and the parent phone was missing long enough.
        if escalation.update(now, active: reason != nil, delayMs: 0, repeatMs: Int64(reach.repeatMinutes) * 60_000) != nil, let r = reason { tell(r) }
        if ticks % 4 == 0 && ownBattery.update(percent: power.percent, charging: power.charging) && alone { tell(.babyBattery) }
    }

    private func tell(_ reason: AlarmReason) {
        let name = settings.babyName.isEmpty ? settings.deviceName : settings.babyName
        notifier.send(settings.reach, text: "schlummerfunk: \(name): \(alarmText(reason))") { [weak self] ok in
            if !ok { self?.escalation.failed(monotonicMs()) }
        }
    }

    /** Four times per second, faster than [tick]. */
    func sendLevel() {
        level = mic.takeLevel()
        let now = monotonicMs()
        if level > BabyMonitor.audibleDb { lastAudible = now }
        // One more second after the last sound, so that the classifier hears all of it.
        recognizer.active = now - lastAudible < 1200 && (!sessions.isEmpty || !served.isEmpty || alone)
        let verdict = recognizer.verdict()
        let above = floor.onLevel(now, db: level, playing: sound.on, changedAt: sound.changedAt)
        let threshold = NoiseGate.threshold(settings.sensitivity)
        noise.onLevel(now, db: level, threshold: threshold, floor: above, counts: level >= threshold, late: false,
            baby: verdict?.kind.human == true, patient: settings.quietLater)
        let message = Live(k: Live.level, db: level, snd: verdict?.kind.id, oth: verdict?.other == true ? true : nil, flr: above)
        sessions.forEach { $0.session.send(message) }
        recentLevels.append(message)
        if recentLevels.count >= 4 {
            sendBackups(now)
            recentLevels = []
        }
    }

    // The camera serves the wishes of all parent phones together.

    private func applyWants() {
        let now = monotonicMs()
        // Browsers come last and only get the picture that the parents have chosen.
        let wants: [Want] = (sessions.filter { !$0.pair.viewer } + sessions.filter { $0.pair.viewer }).map { l in
            var w = l.pair.viewer ? Want(boost: chosen.boost, camera: chosen.camera) : l.want
            w.video = l.picture
            return w
        }
        let watching = wants.filter { $0.video }
        let needed = videoAllowed && !power.hot && now >= cameraBlockedUntil && wants.contains { $0.video || $0.motion }
        var config: CameraConfig?
        if needed, let first = (watching + wants).first(where: { $0.video || $0.motion }) {
            config = CameraConfig(front: first.camera == "front", torch: watching.contains { $0.torch }, boost: wants.contains { $0.boost })
        }
        motionLevel = wants.filter { $0.motion }.map { $0.motionLevel }.max() ?? 0
        if let c = config {
            if camera == nil { createCamera() }
            camera?.set(c)
        } else { releaseCamera() }
        cameraConfig = camera == nil ? nil : config
        for l in sessions {
            let on = cameraConfig != nil && l.picture
            l.session.setVideo(on ? videoTrack : nil)
            if on != l.watching {
                l.watching = on
                if on { log.add(.watching, l.pair.name) }
            }
        }
        changed()
    }

    private func createCamera() {
        guard let r = rtc else { return }
        let source = r.factory.videoSource()
        source.adaptOutputFormat(toWidth: Int32(Camera.width), height: Int32(Camera.height), fps: 20)
        videoSource = source
        let track = r.factory.videoTrack(with: source, trackId: "picture")
        track.add(motionSink)
        videoTrack = track
        motion.reset()
        motionSink.seen.set(monotonicMs())
        camera = Camera(source: source) { [weak self] in
            guard let s = self, s.camera != nil else { return }
            s.cameraBlockedUntil = monotonicMs() + 15_000
            s.log.add(.videoOff)
            s.sessions.forEach { $0.session.send(Ctl(k: Ctl.event, name: "videoOff")) }
            s.applyWants()
        }
    }

    private func releaseCamera() {
        guard let c = camera else { return }
        camera = nil
        sessions.forEach { $0.session.setVideo(nil) }
        videoTrack?.remove(motionSink)
        c.dispose()
        videoTrack = nil
        videoSource = nil
        cameraConfig = nil
    }

    // SessionListener

    private func of(_ session: Session) -> Listener? { (sessions + Array(candidates.values)).first { $0.session === session } }

    func send(_ session: Session, signal: Signal) {
        if let l = of(session) { signaling.send(l.pair.id, signal) }
    }

    func onLive(_ session: Session, message: Live) { of(session)?.lastHeard = monotonicMs() }

    func onControlOpen(_ session: Session) {
        guard let l = of(session) else { return }
        if !l.announced {
            l.announced = true
            if !served.contains(l.pair.id) { log.add(.listening, l.pair.name) }
        }
        sendCaps(l)
        changed()
    }

    private func sendCaps(_ l: Listener) {
        l.sharedKey = workingRelayKey(l)
        let s = settings
        if l.pair.viewer { return l.session.send(Ctl(k: Ctl.caps, name: s.babyName.isEmpty ? nil : s.babyName, videoAllowed: videoAllowed)) }
        l.session.send(Ctl(k: Ctl.caps, name: s.babyName.isEmpty ? nil : s.babyName, videoAllowed: videoAllowed, hasFile: false, relayKey: l.sharedKey,
            symbol: s.babySymbol.isEmpty ? nil : s.babySymbol, photo: s.babyPhoto.isEmpty ? nil : s.babyPhoto, files: store.data.files, light: true))
    }

    func onCtl(_ session: Session, message: Ctl) {
        guard let l = of(session) else { return }
        l.lastHeard = monotonicMs()
        if l.pair.viewer && message.k != Ctl.want { return }
        switch message.k {
        case Ctl.want:
            guard let want = message.want else { return }
            l.want = want
            if !l.pair.viewer { chosen = want }
            applyWants()
        case Ctl.talk:
            let on = message.on == true
            if on && !l.talking { log.add(.talk, l.pair.name) }
            l.talking = on
            onTalking()
            l.remote?.isEnabled = on
            changed()
        case Ctl.sound:
            let name = message.name ?? "white"
            var source: SoundPlayer.Source?
            switch name {
            case "app", "link", "next": source = nil // an iPhone lets no app start the music of another one
            case "file": source = message.file.flatMap { id in store.data.files.first { $0.id == id } }.map { .file(blobs.file($0.id)) }
            default: source = .noise(name)
            }
            if message.on != true { sound.stop() }
            else if let s = source { sound.play(s, percent: message.volume ?? 50, minutes: message.minutes ?? 0, now: monotonicMs()) }
            else { session.send(Ctl(k: Ctl.event, name: "soundFailed")) }
            changed()
        case Ctl.light:
            let before = light
            light = min(max(message.volume ?? 0, 0), 100)
            let minutes = message.minutes ?? 0
            lightUntil = (1...1440).contains(minutes) ? monotonicMs() + Int64(minutes) * 60_000 : 0
            if before == 0 && light > 0 { log.add(.light, l.pair.name) }
            changed()
        case Ctl.get:
            let photo = settings.babyPhoto
            if !photo.isEmpty && photo == message.file && blobs.has(photo) {
                session.sendFile(FileMessage(k: FileMessage.file, id: photo, kind: FileMessage.photo, size: blobs.size(photo)), from: blobs.file(photo))
            }
        case Ctl.delete:
            guard let id = message.file, store.data.files.contains(where: { $0.id == id }) else { return }
            sound.stop()
            blobs.delete(id)
            store.update { d in d.files = d.files.filter { $0.id != id } }
            sessions.forEach(sendCaps)
        default: break
        }
    }

    private func onTalking() { sound.ducked = sessions.contains { $0.talking } }

    private func filesOf(_ session: Session) -> FileReceiver? { of(session).flatMap { $0.pair.viewer ? nil : $0.files } }
    func onFile(_ session: Session, message: FileMessage) { filesOf(session)?.onMessage(message) }
    func onFileData(_ session: Session, data: Data) { filesOf(session)?.onData(data) }
    func onTracks(_ session: Session, audio: RTCAudioTrack?, video: RTCVideoTrack?) {}

    func onState(_ session: Session, connected: Bool, failed: Bool) {
        guard let l = of(session) else { return }
        if connected {
            mic.reset()
            if l.remote == nil {
                l.remote = session.remoteAudio()
                l.remote?.isEnabled = l.talking
            }
        } else if l.talking { // nobody must be heard forever because "off" got lost
            l.talking = false
            onTalking()
            l.remote?.isEnabled = false
        }
        changed()
    }

    func fill(_ state: inout UiState) {
        let connected = sessions.filter { $0.session.connected }
        state.listeners = connected.map { ListenerState(id: $0.pair.id, name: $0.pair.name, route: $0.route, watching: $0.watching, talking: $0.talking, viewer: $0.pair.viewer) }
        state.listeners += store.data.pairs.filter { p in served.contains(p.id) && !connected.contains { $0.pair.id == p.id } }
            .map { ListenerState(id: $0.id, name: $0.name, route: .backup, watching: false, talking: false) }
        state.micLevel = ownMicrophone != nil || !connected.isEmpty ? level : nil
        state.alone = alone
        state.micOk = micWasOk
        state.cameraOn = cameraConfig != nil
        state.soundOn = sound.on
        state.hot = power.hot
        state.light = light
        state.noisy = noise.active
        state.movedAt = movedAt
        state.battery = power.percent
        state.charging = power.charging
    }
}
