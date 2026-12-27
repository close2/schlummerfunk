import Foundation
import WebRTC

/** A time that an audio thread writes and the main queue reads. */
final class Moment {
    private let lock = NSLock()
    private var value: Int64 = 0
    func set(_ v: Int64) { lock.lock(); value = v; lock.unlock() }
    func get() -> Int64 { lock.lock(); defer { lock.unlock() }; return value }
}

/** Notices when a picture arrives. */
final class PictureSeen: NSObject, RTCVideoRenderer {
    let at = Moment()
    func setSize(_ size: CGSize) {}
    func renderFrame(_ frame: RTCVideoFrame?) { if frame != nil { at.set(monotonicMs()) } }
}

/** The phone of the parents: plays the sound and watches over everything. */
final class ParentMonitor: Monitor {
    /** Barking for ten minutes is one entry, not a hundred. */
    private static let sameNoiseMs: Int64 = 120_000
    private static let insistMs: Int64 = 60_000
    private static let longGapMs: Int64 = 5 * 60_000
    private static let staleMs: Int64 = 5_000
    /** Reports in one message of the emergency path. */
    private static let maxLive = 20

    private let queue = DispatchQueue.main
    fileprivate let store: Store
    fileprivate let signaling: Signaling
    fileprivate let log: EventLog
    fileprivate let blobs: Blobs
    private let notifier: Notifier
    /** Continues after the system has ended the app: a missing connection is then never just a wrong setup. */
    fileprivate let resumed: Bool
    /** This phone has any network. */
    fileprivate let online: () -> Bool
    fileprivate let changed: () -> Void

    private var babies: [Baby] = []
    fileprivate let alarms = AlarmBook()
    private var expiry: [Ringing: Int64] = [:]
    private let player = AlarmPlayer()
    private let ownBattery = BatteryWatch()
    fileprivate var rtc: Rtc?
    fileprivate let voice = MicMeter()
    private var external: String?
    private var mutedSince: Int64 = 0
    /** The headphones or the like that the parents know about. */
    private var knownOutput: String?
    private var outputSince: Int64 = 0
    private var outputGoneAt: Int64 = 0
    private let playedAt = Moment()
    private let playWatch = PlayWatch()
    private var ticks = 0
    fileprivate var beat = 0
    private(set) var ringing: [Ringing] = []
    private var testUntil: Int64 = 0
    private let escalation = Escalation()

    fileprivate var settings: Settings { store.data.settings }

    init(store: Store, signaling: Signaling, log: EventLog, blobs: Blobs, notifier: Notifier, resumed: Bool, online: @escaping () -> Bool, changed: @escaping () -> Void) {
        self.store = store
        self.signaling = signaling
        self.log = log
        self.blobs = blobs
        self.notifier = notifier
        self.resumed = resumed
        self.online = online
        self.changed = changed
    }

    func start() {
        build()
        player.keepAlive()
        knownOutput = Output.external()
        nobodyWatches() // left over from a crash
        onPairsChanged()
    }

    /** The user interface is gone: camera and light of the baby phone must not stay on. */
    func nobodyWatches() {
        for p in store.data.pairs where p.role == .parent && p.want.video {
            var want = p.want
            want.video = false
            setWant(p.id, want)
        }
    }

    private func build() {
        let played = playedAt
        rtc = Rtc(role: .parent, onPlayed: { _, _ in played.set(monotonicMs()) }, onSamples: { [weak self] samples, rate in
            self?.voice.onSamples(samples, sampleRate: rate, channels: 1)
        })
    }

    /**
     * WebRTC may give up playing after an error, and everything else would still look fine.
     * Therefore it has to prove all the time that it plays.
     */
    private func checkPlayback(_ now: Int64) {
        let last = playedAt.get()
        // If WebRTC has never told that it plays on this phone, its silence proves nothing.
        if playWatch.restart(now, expected: last != 0 && babies.contains { $0.link.state == .connected }, playedAt: last) {
            Diag.log("nothing is played, starting audio again")
            babies.forEach { $0.beforeRebuild() }
            rtc?.dispose()
            build()
            babies.forEach { $0.link.start(now) }
        }
        babies.forEach { $0.checkBackupPlayback(now) }
        if alarms.set("", .playback, playWatch.failed(now) || babies.contains { $0.backupWatch.failed(now) }) { Diag.log("this phone cannot play") }
    }

    private func checkOutput(_ now: Int64) {
        external = Output.external()
        if !Output.muted || settings.playback == .alerts || babies.isEmpty { mutedSince = 0 } else if mutedSince == 0 { mutedSince = now }
        _ = alarms.set("", .muted, mutedSince != 0 && now - mutedSince > 8_000) // not while somebody is just turning it
        checkMoved(now)
    }

    /** A car or a speaker connects at night, and the sound of the baby goes there. */
    private func checkMoved(_ now: Int64) {
        guard let device = external else {
            outputSince = 0
            if outputGoneAt == 0 { outputGoneAt = now }
            if now - outputGoneAt > 10 * 60_000 { knownOutput = nil } // a bad connection is not news every minute
            return
        }
        outputGoneAt = 0
        if device == knownOutput { outputSince = 0; return }
        if outputSince == 0 { outputSince = now }
        if now - outputSince < 3_000 { return }
        knownOutput = device
        if settings.playback != .alerts && !babies.isEmpty { _ = raise("", .output, forMs: 30_000) }
    }

    func stop(byUser: Bool) {
        babies.forEach { $0.close() }
        babies = []
        player.stop()
        ringing = []
        rtc?.dispose()
        rtc = nil
    }

    func onPairsChanged() {
        let pairs = store.data.pairs.filter { $0.role == .parent }
        for b in babies where !pairs.contains(where: { $0.id == b.id }) {
            b.close()
            alarms.forget(b.id)
        }
        babies = babies.filter { b in pairs.contains { $0.id == b.id } }
        for p in pairs where baby(p.id) == nil {
            let b = Baby(p.id, self)
            babies.append(b)
            b.link.start(monotonicMs())
        }
        changed()
    }

    fileprivate func baby(_ id: String) -> Baby? { babies.first { $0.id == id } }

    func watchdogFired() {
        log.add(.watchdog)
        _ = raise("", .watchdog, forMs: 60_000)
    }

    func testAlarm(_ on: Bool) {
        testUntil = on ? monotonicMs() + 5_000 : 0
        ring(monotonicMs())
    }

    func silence() {
        alarms.silence(monotonicMs())
        testUntil = 0
        escalation.confirm()
        ring(monotonicMs())
        changed()
    }

    @discardableResult
    fileprivate func raise(_ id: String, _ reason: AlarmReason, forMs: Int64? = nil) -> Bool {
        if let ms = forMs { expiry[Ringing(source: id, reason: reason)] = monotonicMs() + ms }
        return alarms.set(id, reason, true)
    }

    func onSignal(id: String, signal: Signal) { baby(id)?.onSignal(signal) }
    func onReachable(id: String) { baby(id)?.link.onReachable(monotonicMs()) }
    func onNetworkChange(_ now: Int64) { babies.forEach { $0.link.onNetworkChange(now) } }
    func onIceServers() {
        for b in babies {
            b.session?.setServers(signaling.iceServers(b.id))
            b.link.onChance(monotonicMs())
        }
    }

    func onSettings() {
        babies.forEach { $0.applyVolume() }
        changed()
    }

    func onAudioRestored() {
        player.keepAlive()
        player.resume()
        babies.forEach { $0.restartBackup() }
    }

    func setWant(_ id: String, _ want: Want) {
        store.update { d in d.pairs = d.pairs.map { p in var p = p; if p.id == id { p.want = want }; return p } }
        baby(id)?.sendWant()
        changed()
    }

    func talk(_ id: String, _ on: Bool) { baby(id)?.talk(on) }

    func sound(_ id: String, on: Bool, name: String, volume: Int, minutes: Int, file: String = "") {
        guard let b = baby(id) else { return }
        b.soundFailed = false
        b.session?.send(Ctl(k: Ctl.sound, on: on, name: name, volume: volume, minutes: minutes, file: file.isEmpty ? nil : file))
    }

    func light(_ id: String, percent: Int, minutes: Int) { baby(id)?.session?.send(Ctl(k: Ctl.light, volume: percent, minutes: minutes)) }

    func pause(_ id: String, _ on: Bool) {
        baby(id)?.pauseAlerts(on)
        ring(monotonicMs())
        changed()
    }

    func sendFile(_ id: String, _ url: URL, name: String) { baby(id)?.sendFile(url, name) }
    func deleteFile(_ id: String, _ file: String) { baby(id)?.session?.send(Ctl(k: Ctl.delete, file: file)) }
    func videoTrack(_ id: String) -> RTCVideoTrack? { baby(id)?.video }

    func fault(_ id: String) -> Fault { baby(id)?.fault ?? .unknown }
    var allConnected: Bool { !babies.isEmpty && babies.allSatisfy { $0.link.state == .connected } }

    func tick(_ now: Int64) {
        ticks += 1
        if ticks % 4 == 0 {
            beat += 1
            for b in babies {
                b.session?.send(Live(k: Live.heartbeat, n: beat))
                b.readStats()
            }
            checkOutput(now)
            let power = readPower()
            if ownBattery.update(percent: power.percent, charging: power.charging) {
                log.add(.parentBattery, detail: "\(power.percent ?? 0)")
                _ = alarms.set("", .parentBattery, false) // ring again at the next limit
                raise("", .parentBattery)
            } else if power.charging { _ = alarms.set("", .parentBattery, false) }
        }
        babies.forEach { $0.tick(now) }
        checkPlayback(now)
        for (key, end) in expiry where now >= end {
            expiry.removeValue(forKey: key)
            _ = alarms.set(key.source, key.reason, false)
        }
        ring(now)
        callForHelp(now)
        changed()
    }

    /** The alarm rings and nobody silences it: perhaps nobody is near this phone. */
    private func callForHelp(_ now: Int64) {
        let reach = settings.reach
        let open = ringing.filter { $0.reason.urgent || $0.reason == .noise }
        guard escalation.update(now, active: reach.ready && !open.isEmpty, delayMs: Int64(reach.delayMinutes) * 60_000, repeatMs: Int64(reach.repeatMinutes) * 60_000) != nil,
              let first = open.first else { return }
        let name = store.data.pairs.first { $0.id == first.source }?.name ?? settings.deviceName
        notifier.send(reach, text: "schlummerfunk: \(name): \(alarmText(first.reason)). \(L("reach_nobody"))") { [weak self] ok in
            if !ok { self?.escalation.failed(monotonicMs()) }
        }
    }

    private func ring(_ now: Int64) {
        ringing = alarms.ringing(now)
        let tone: AlarmPlayer.Tone
        if now < testUntil || ringing.contains(where: { $0.reason.urgent }) { tone = .alarm }
        // Without sound from the baby a soft chime alone may not wake anybody.
        else if settings.playback == .alerts && ringing.contains(where: { $0.reason == .noise && alarms.age($0.source, $0.reason, now) > ParentMonitor.insistMs }) { tone = .alarm }
        else if !ringing.isEmpty { tone = .chime }
        else { tone = .none }
        player.play(tone, settings: settings, gradually: now >= testUntil)
    }

    func fill(_ state: inout UiState) {
        state.babies = babies.map { $0.state() }
        state.problems = alarms.active()
        state.ringing = !ringing.isEmpty
        state.output = external
    }

    fileprivate final class Baby: ParentLinkActions, SessionListener {
        let id: String
        private unowned let m: ParentMonitor
        private(set) lazy var link = ParentLink(actions: self)
        var session: Session?
        private var resetAt: Int64 = 0
        private var watch = LinkWatch(startedAt: monotonicMs())
        private let battery = BatteryWatch()
        /** Opens the playback, the other one alarms. Only that one leaves out a soothing sound. */
        private let gate = NoiseGate()
        private let noise = NoiseAlert()
        private let filter = NoiseFilter()
        private var quietSince: Int64 = 0
        private var quietStored: Int64 = 0
        private var lastNoise: Int64 = 0
        private var loudAt: Int64 = -10_000
        private var sounds: [Heard] = []
        private let helloSequence = SignalSequence()

        // The emergency path. It counts like the other one, but the link goes on trying to repair itself.
        private let asker = BackupAsker()
        private var backupPlayer: BackupPlayer?
        private var backupBeat: Int64 = 0
        private let backupSwitch = BackupSwitch(startedAt: monotonicMs())
        let backupWatch = PlayWatch()
        private let backupPlayedAt = Moment()
        /** Its sound is good, so WebRTC must not be heard as well, although a part of it may get through. */
        private var backupSounds: Bool { backupPlayer.map { $0.works && monotonicMs() - $0.decodedAt < 3_000 } ?? false }
        /** When the baby phone has answered in any way. */
        private var signalAt = -Fault.recentMs - 1
        private(set) var fault = Fault.unknown
        private var shownRoute: Route { asker.active && backupBeat > 0 ? .backup : route }

        private var lastBeat: Int64 = 0
        private var lastSound: Int64 = 0
        private var packets: Int64 = -1
        private var level = SILENCE_DB
        private var route = Route.none
        private var latest = Live()
        private var wasCharging: Bool?
        private var micOk = true
        private var stopped = false
        private var outdated = false
        private var videoAllowed = false
        private var hasFile = false
        private var stored: [SoundFile]?
        var soundFailed = false
        private var loud = false
        private var gaps: [String] = []
        private var alarmAt: Int64 = 0
        private var sending: Int?
        private var sendingId = ""
        private var receiver: FileReceiver?
        private(set) var health = LinkHealth.waiting
        private var everConnected = false
        private var talkSource: RTCAudioSource?
        private var talkSince: Int64 = 0
        private var voiceLevel = SILENCE_DB
        private var loudest = SILENCE_DB
        private var talkTrack: RTCAudioTrack?
        private var audio: RTCAudioTrack?
        private(set) var video: RTCVideoTrack?
        private var videoEpoch = 0
        private let pictures = PictureSeen()
        /** Since when there should be a picture, and when it was asked for again. */
        private var pictureSince: Int64 = 0
        private var pictureAskedAt: Int64 = 0
        private var pictureAge = 0
        private let pause = AlertPause()
        private var movedAt: Int64 = 0
        private var hasLight = false
        private var watchedUntil: Int64 = 0
        private var lostAt: Int64 = 0

        private var pair: StoredPair? { m.store.data.pairs.first { $0.id == id } }
        private var name: String { pair?.name ?? "" }
        private var settings: Settings { m.settings }

        init(_ id: String, _ monitor: ParentMonitor) {
            self.id = id
            m = monitor
            if monitor.resumed { quietSince = pair?.quietSince ?? 0 }
            receiver = FileReceiver(blobs: monitor.blobs, answer: { [weak self] in self?.session?.send($0) },
                accept: { $0.kind == FileMessage.photo && $0.size <= Limits.maxPhoto },
                done: { [weak self] message in if self?.pair?.ownProfile == false { self?.update { $0.photo = message.id } } })
        }

        private func update(_ change: (inout StoredPair) -> Void) {
            let id = self.id
            m.store.update { d in d.pairs = d.pairs.map { p in var p = p; if p.id == id { change(&p) }; return p } }
        }

        func pauseAlerts(_ on: Bool) {
            if on == pause.on { return }
            if on {
                pause.start(monotonicMs())
                m.expiry.removeValue(forKey: Ringing(source: id, reason: .noise))
                _ = m.alarms.set(id, .noise, false)
                m.log.add(.paused, name)
            } else {
                pause.stop()
                m.log.add(.pauseOver, name)
            }
        }

        /** A picture that stands still looks like a baby that sleeps well. */
        private func checkPicture(_ now: Int64) {
            if pair?.want.video != true || latest.video != true || latest.lim == 0 || health != .ok || asker.active { pictureSince = now }
            let age = now - max(pictures.at.get(), pictureSince)
            pictureAge = age > ParentMonitor.staleMs ? Int(age / 1000) : 0
            if age > 2 * ParentMonitor.staleMs && now - pictureAskedAt > 30_000 {
                pictureAskedAt = now
                Diag.log("no picture for \(age) ms")
                sendWant()
            }
        }

        /** Name and picture come from the baby phone, unless others were chosen here. */
        private func useProfile(_ message: Ctl) {
            guard let old = pair, !old.ownProfile else { return }
            let name = message.name.map { String(String($0.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) }.map(Character.init))
                .trimmingCharacters(in: .whitespaces).prefix(40)) } ?? ""
            update { p in
                if !name.isEmpty { p.name = name }
                p.symbol = String((message.symbol ?? "").prefix(16))
                if message.photo == nil { p.photo = "" }
            }
            guard let photo = message.photo, photo != old.photo, Blobs.isId(photo) else { return }
            if m.blobs.has(photo) { update { $0.photo = photo } } else { session?.send(Ctl(k: Ctl.get, file: photo)) }
        }

        func sendFile(_ url: URL, _ name: String) {
            if stored == nil || (sending ?? -1) >= 0 { return }
            sending = 0
            m.changed()
            let blobs = m.blobs
            DispatchQueue.global(qos: .utility).async { [weak self] in
                // Files from other apps must be asked for.
                let scoped = url.startAccessingSecurityScopedResource()
                let blob = blobs.add(from: url, limit: Limits.maxSound)
                if scoped { url.stopAccessingSecurityScopedResource() }
                DispatchQueue.main.async {
                    guard let b = self else { return }
                    guard let blob = blob, let s = b.session, s.controlOpen else {
                        Diag.log("file not sent, readable=\(blob != nil)")
                        if let blob = blob { blobs.delete(blob) }
                        b.sending = -1
                        return b.m.changed()
                    }
                    b.sendingId = blob
                    s.sendFile(FileMessage(k: FileMessage.file, id: blob, kind: FileMessage.sound, name: name, size: blobs.size(blob)), from: blobs.file(blob)) { percent in
                        b.sending = min(percent, 99)
                        b.m.changed()
                    }
                }
            }
        }

        private func sendingEnds(_ ok: Bool) {
            if sendingId.isEmpty { return }
            m.blobs.delete(sendingId)
            sendingId = ""
            sending = ok ? nil : -1
            m.changed()
        }

        func onFile(_ session: Session, message: FileMessage) {
            if message.k == FileMessage.done { if message.id == sendingId { sendingEnds(message.ok) } } else { receiver?.onMessage(message) }
        }

        func onFileData(_ session: Session, data: Data) { receiver?.onData(data) }

        // ParentLinkActions

        func reset(sid: String) {
            closeSession()
            resetAt = monotonicMs()
            guard let r = m.rtc else { return }
            session = Session(queue: .main, rtc: r, role: .parent, sid: sid, deviceName: settings.deviceName, servers: m.signaling.iceServers(id), listener: self)
        }

        func sendHello(sid: String) {
            var hello = Signal.make(Signal.hello, sid: sid, to: nil)
            hello.name = settings.deviceName
            hello = helloSequence.number(hello)
            hello.n += 1_000_000 // the session numbers its own signals from 1
            m.signaling.send(id, hello)
        }

        func sendRestart() {
            Diag.log("asking for repair")
            session?.askForRepair()
        }

        /** See `BackupSwitch`. */
        private func checkBackup(_ now: Int64, heard: Int64) {
            let needed = backupSwitch.needed(now, heard: heard) && !stopped
            if needed != asker.active {
                Diag.log("emergency path \(needed ? "on" : "off")")
                m.signaling.setUrgent(id, needed)
                if needed { asker.start(now) } else {
                    endBackup()
                    applyVolume()
                }
                m.changed()
            }
            if let ask = asker.tick(now) { m.signaling.send(id, ask) }
            backupPlayer?.tick()
            if needed { applyVolume() }
        }

        func checkBackupPlayback(_ now: Int64) {
            if !backupWatch.restart(now, expected: asker.active && backupPlayer != nil && health == .ok, playedAt: backupPlayedAt.get()) { return }
            Diag.log("the emergency path is not played, starting it again")
            backupPlayer?.stop()
            backupPlayer = nil // the next message makes a new one
        }

        private func endBackup() {
            asker.stop()
            backupPlayer?.stop()
            backupPlayer = nil
            backupBeat = 0
        }

        /** After a phone call or the like. */
        func restartBackup() { backupPlayer?.restart() }

        private func onBackupSound(_ signal: Signal) {
            let now = monotonicMs()
            if !signal.compatible || !asker.accepts(now, signal) { return }
            signalAt = now
            let all = (signal.live ?? []).prefix(ParentMonitor.maxLive)
            let packets = (signal.opus ?? signal.adpcm).map(OpusPackets.decode) ?? []
            if !packets.isEmpty && backupPlayer == nil {
                let played = backupPlayedAt
                backupPlayer = BackupPlayer { played.set(monotonicMs()) }
            }
            for beat in all where beat.k == Live.heartbeat {
                backupBeat = now
                onLive(beat, now)
            }
            let levels = all.filter { $0.k == Live.level }
            for (at, l) in zip(asker.levelTimes(now, count: levels.count), levels) { onLive(l, at) }
            applyVolume()
            backupPlayer?.add(packets, adpcm: signal.opus == nil)
        }

        func onSignal(_ signal: Signal) {
            if signal.k == Signal.sound { return onBackupSound(signal) }
            guard let s = session, signal.to == s.sid else { return }
            let now = monotonicMs()
            signalAt = now
            switch signal.k {
            case Signal.bye:
                Diag.log("session ended by the baby phone, \((signal.why ?? "").prefix(20))")
                if signal.why == Signal.byUser {
                    stopped = true
                    m.alarms.forget(id) // for example "not charging": it was unplugged first
                }
                link.onBye(now)
            case Signal.offer:
                if !signal.compatible || signal.sdp == nil { outdated = true; return }
                outdated = false
                if stopped { // it has been started again and gets the same time to connect as at the beginning
                    stopped = false
                    watch = LinkWatch(startedAt: now)
                }
                if link.onOffer(now, to: signal.to) { s.onSignal(signal) }
            default:
                if signal.sid == s.peerSid || s.peerSid == nil { s.onSignal(signal) }
            }
        }

        func tick(_ now: Int64) {
            // If the user interface dies while the button is held, nobody sends the end.
            if talkTrack != nil && now - talkSince > 60_000 { talk(false) }
            // While the baby phone itself reports a dead microphone, missing sound is not the network's fault.
            let heard = micOk && lastBeat > 0 ? min(lastBeat, lastSound) : lastBeat
            let alive = heard > 0 && now - heard < ParentLink.aliveMs
            checkBackup(now, heard: heard)
            // Sound counts once it is unpacked, so that a message without any does not look like a quiet baby.
            let backup = micOk && backupBeat > 0 ? min(backupBeat, backupPlayer?.decodedAt ?? 0) : backupBeat
            let last = max(heard, backup)
            if last > 0 {
                watchedUntil = max(last, watchedUntil)
                watch.alive(watchedUntil)
            }
            link.calm = asker.active && backup > 0 && now - backup < ParentLink.aliveMs
            if session == nil && now - resetAt > 5_000 { link.start(now) } // it could not be created
            else { link.tick(now, alive: alive) }
            let old = health
            health = watch.health(now, warnMs: Int64(settings.warnSeconds) * 1000, alarmMs: Int64(settings.alarmSeconds) * 1000)
            fault = health == .ok || stopped ? .unknown
                : Fault.of(network: m.online(), server: m.signaling.serverAnswers(id), baby: now - signalAt <= Fault.recentMs)
            if health != old {
                Diag.log("connection \(old.rawValue) -> \(health.rawValue), \((now - watchedUntil) / 1000) s, link \(link.state), route \(shownRoute.rawValue), fault \(fault)")
                if health == .lost {
                    lostAt = now
                    m.log.add(.lost, name)
                }
                if health == .ok {
                    // Nobody knows what happened during a long interruption.
                    if quietSince == 0 || (now - lostAt > ParentMonitor.longGapMs && old == .lost) { awake() }
                    m.log.add(old == .lost || (everConnected && old == .waiting) ? .restored : .connected, name, detail: shownRoute.rawValue)
                    everConnected = true
                }
            }
            let lost = health == .lost && !stopped
            _ = m.alarms.set(id, .stopped, stopped)
            _ = m.alarms.set(id, .connection, lost && (everConnected || m.resumed))
            _ = m.alarms.set(id, .notConnected, lost && !everConnected && !m.resumed)
            checkPicture(now)
            if pause.update(now, noisy: noise.active) { m.log.add(.pauseOver, name) }
            if talkTrack != nil {
                voiceLevel = m.voice.takeLevel()
                loudest = max(loudest, voiceLevel)
            }
            if health != .ok && level > SILENCE_DB { level = SILENCE_DB; applyVolume() }
        }

        func readStats() {
            guard let s = session else { return }
            s.stats { [weak self, weak s] stats in
                guard let b = self, s === b.session else { return }
                if stats.audioPackets > b.packets {
                    b.packets = stats.audioPackets
                    if b.packets > 0 { b.lastSound = monotonicMs() }
                }
                if stats.route != b.route {
                    b.route = stats.route
                    Diag.log("route \(b.route.rawValue), \(stats.rttMs ?? -1) ms")
                }
                if b.m.beat % 150 == 0 { Diag.log("route \(b.route.rawValue), \(stats.rttMs ?? -1) ms, \(stats.audioPackets) packets, \(stats.lost) lost") }
            }
        }

        // SessionListener

        func send(_ session: Session, signal: Signal) { m.signaling.send(id, signal) }

        func onLive(_ session: Session, message: Live) {
            if session !== self.session { return }
            let now = monotonicMs()
            if message.k == Live.heartbeat { lastBeat = now }
            // Twice the same noise would look like two.
            if message.k != Live.level || !asker.active || now - backupBeat > 3_000 { onLive(message, now) }
        }

        /** Over whatever path. */
        private func onLive(_ message: Live, _ now: Int64) {
            switch message.k {
            case Live.level:
                guard let db = message.db else { return }
                level = db
                let open = gate.open
                let threshold = NoiseGate.threshold(settings.sensitivity)
                let loud = level >= threshold
                let verdict = message.snd.map { Verdict(kind: SoundKind.of($0) ?? .unknown, other: message.oth == true) }
                let counts = settings.filterOthers ? filter.counts(now, loud: loud, verdict: verdict) : loud
                if loud { loudAt = now }
                // A bark is over before it is recognised.
                if let v = verdict, now - loudAt < 1500 { heard(v.kind, settings.filterOthers && v.other && !(loud && counts)) }
                if counts { lastNoise = wallClockMs() }
                _ = gate.onLevel(now, db: counts ? max(level, threshold) : SILENCE_DB, thresholdDb: threshold)
                if noise.onLevel(now, db: level, threshold: threshold, floor: message.flr, counts: counts, late: settings.filterOthers,
                    baby: verdict?.kind.human == true, patient: settings.quietLater) { m.log.add(.noise, name) }
                if noise.active {
                    if counts { awake() }
                    // Again and again, so that it rings as long as the baby cries.
                    if !pause.on && (settings.noiseAlert || settings.playback == .alerts) { m.raise(id, .noise, forMs: 30_000) }
                }
                if open != gate.open { applyVolume() }
                m.changed()
            case Live.heartbeat:
                latest = message
                let ok = message.mic == nil || message.mic == "ok"
                if ok != micOk {
                    micOk = ok
                    if !ok { m.log.add(.micFailed, name, detail: message.mic ?? "") }
                }
                _ = m.alarms.set(id, .microphone, !ok)
                if battery.update(percent: message.bat, charging: message.chg) {
                    m.log.add(.babyBattery, name, detail: "\(message.bat ?? 0)")
                    _ = m.alarms.set(id, .babyBattery, false)
                    m.raise(id, .babyBattery)
                } else if message.chg == true { _ = m.alarms.set(id, .babyBattery, false) }
                if wasCharging == true && message.chg == false {
                    m.log.add(.unplugged, name)
                    m.raise(id, .babyUnplugged)
                } else if message.chg == true { _ = m.alarms.set(id, .babyUnplugged, false) }
                if let c = message.chg { wasCharging = c }
                if m.alarms.set(id, .babyHot, message.hot == true) { m.log.add(.hot, name) }
            default: break
            }
        }

        /** Remembers what was heard, so that the parents can see in the morning what may have woken the baby. */
        private func heard(_ kind: SoundKind, _ filtered: Bool) {
            let now = wallClockMs()
            if let i = sounds.lastIndex(where: { $0.kind == kind.id && $0.filtered == filtered && now - $0.to < ParentMonitor.sameNoiseMs }) {
                var same = sounds.remove(at: i)
                same.to = now
                sounds.append(same)
                return
            }
            sounds.append(Heard(from: now, to: now, kind: kind.id, filtered: filtered))
            if sounds.count > 12 { sounds.removeFirst() }
            if kind != .unknown { m.log.add(.sound, name, detail: kind.id + (filtered ? " filtered" : "")) }
        }

        /** The baby makes more than a single sound: the quiet time starts again. */
        private func awake() {
            quietSince = wallClockMs()
            if quietSince - quietStored < 60_000 { return }
            quietStored = quietSince
            let since = quietSince
            update { $0.quietSince = since }
        }

        func onCtl(_ session: Session, message: Ctl) {
            switch message.k {
            case Ctl.caps:
                videoAllowed = message.videoAllowed == true
                hasFile = message.hasFile == true
                loud = message.loud == true
                var seen = Set<String>()
                gaps = (message.gaps ?? []).filter { Ctl.allGaps.contains($0) && seen.insert($0).inserted }
                alarmAt = message.alarmAt ?? 0
                hasLight = message.light == true
                stored = message.files?.filter { Blobs.isId($0.id) }
                if let key = message.relayKey { useRelayKey(key) }
                useProfile(message)
            case Ctl.event:
                switch message.name {
                case "motion":
                    m.log.add(.motion, name)
                    movedAt = wallClockMs()
                    m.raise(id, .motion, forMs: 30_000)
                case "soundFailed":
                    soundFailed = true
                    m.log.add(.soundFailed, name)
                case "videoOff": m.log.add(.videoOff, name)
                default: break
                }
            default: break
            }
            m.changed()
        }

        /** The baby phone passes on a key that works. An own one that works as well stays. */
        private func useRelayKey(_ key: String) {
            if !(16...300).contains(key.count) || key == pair?.relayKey || m.signaling.keyAccepted(id) { return }
            update { $0.relayKey = key }
            m.signaling.setRelayKey(id, key)
        }

        func onControlOpen(_ session: Session) { sendWant() }

        func sendWant() {
            // Watching is not remembered: after an interruption of the app the camera stays off.
            if let want = pair?.want { session?.send(Ctl(k: Ctl.want, want: want)) }
        }

        func onTracks(_ session: Session, audio: RTCAudioTrack?, video: RTCVideoTrack?) {
            if session !== self.session { return }
            self.audio = audio
            applyVolume()
            if self.video !== video {
                self.video?.remove(pictures)
                self.video = video
                video?.add(pictures)
                videoEpoch += 1
            }
        }

        func onState(_ session: Session, connected: Bool, failed: Bool) {
            if session !== self.session { return }
            if failed { link.onFailed(monotonicMs()) }
            // WebRTC may open the microphone for every connection. Here it is only wanted while somebody talks.
            if connected && talkTrack == nil { m.rtc?.setMicrophone(false) }
        }

        func applyVolume() {
            var on = talkTrack == nil
            switch settings.playback {
            case .continuous: break
            case .noise: on = on && gate.open
            case .alerts: on = false
            }
            // The volume keys of the phone do the rest.
            let gain = on ? Double(min(max(settings.gainPercent, 0), 800)) / 100 : 0
            audio?.source.volume = backupSounds ? 0 : gain
            backupPlayer?.gain = Float(gain)
        }

        func talk(_ on: Bool) {
            if on == (talkTrack != nil) || (on && session?.connected != true) { return }
            if on, let r = m.rtc, let s = session {
                let source = r.factory.audioSource(with: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil))
                let track = r.factory.audioTrack(with: source, trackId: "talk")
                talkSource = source
                talkTrack = track
                talkSince = monotonicMs()
                m.voice.reset()
                voiceLevel = SILENCE_DB
                loudest = SILENCE_DB
                r.setMicrophone(true)
                s.send(Ctl(k: Ctl.talk, on: true))
                s.setTalk(track)
            } else { endTalk() }
            applyVolume() // half duplex: no echo and no feedback
            m.changed()
        }

        private func endTalk() {
            if talkTrack == nil { return }
            session?.send(Ctl(k: Ctl.talk, on: false))
            session?.setTalk(nil)
            m.rtc?.setMicrophone(false)
            Diag.log("talked for \(monotonicMs() - talkSince) ms, loudest \(loudest) dB")
            talkTrack = nil
            talkSource = nil
        }

        func beforeRebuild() {
            closeSession()
            endBackup() // the next tick starts it again
        }

        private func closeSession() {
            endTalk()
            if video != nil { videoEpoch += 1 }
            video?.remove(pictures)
            video = nil
            audio = nil
            packets = -1
            lastBeat = 0
            lastSound = 0
            route = .none
            session?.close()
            session = nil
            receiver?.close()
            sendingEnds(false)
        }

        func close() {
            link.stop()
            endBackup()
            closeSession()
        }

        func state() -> BabyState {
            let now = monotonicMs()
            let p = pair
            // In whole seconds, so that the state does not change all the time.
            let paused = pause.left(now).map { (wallClockMs() + $0.latest) / 1000 * 1000 } ?? 0
            return BabyState(id: id, name: p?.name ?? "", health: health, secondsSilent: watchedUntil > 0 ? Int((now - watchedUntil) / 1000) : 0, fault: fault, route: shownRoute,
                level: talkTrack != nil ? voiceLevel : level, noisy: talkTrack == nil && gate.open, quietSince: quietSince, lastNoise: lastNoise, sounds: sounds,
                battery: latest.bat, charging: latest.chg, micOk: micOk, stopped: stopped, outdated: outdated, videoAllowed: videoAllowed,
                videoOn: latest.video == true, videoEpoch: videoEpoch, videoLimit: latest.lim, soundOn: latest.sound == true, hasSoundFile: hasFile, files: stored,
                soundFailed: soundFailed, sending: sending, symbol: p?.symbol ?? "", photo: p?.photo ?? "", loud: loud, gaps: gaps, alarmAt: alarmAt,
                talking: talkTrack != nil, pictureAge: pictureAge, pausedLatest: paused, light: hasLight ? latest.lit ?? 0 : nil, lightHidden: latest.vis == false,
                crying: noise.active, movedAt: movedAt)
        }
    }
}
