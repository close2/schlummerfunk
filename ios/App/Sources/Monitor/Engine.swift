import AVFoundation
import Combine
import Network
import UIKit
import WebRTC

/** Addresses of this phone in the local network, for the pairing code. */
func ownAddresses() -> [String] {
    var result: [String] = []
    var list: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&list) == 0, let first = list else { return [] }
    defer { freeifaddrs(list) }
    var next: UnsafeMutablePointer<ifaddrs>? = first
    while let p = next {
        next = p.pointee.ifa_next
        let name = String(cString: p.pointee.ifa_name)
        guard name.hasPrefix("en"), let address = p.pointee.ifa_addr, (p.pointee.ifa_flags & UInt32(IFF_UP)) != 0 else { continue }
        let family = Int32(address.pointee.sa_family)
        if family != AF_INET && family != AF_INET6 { continue }
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        let size = socklen_t(family == AF_INET ? MemoryLayout<sockaddr_in>.size : MemoryLayout<sockaddr_in6>.size)
        if getnameinfo(address, size, &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) != 0 { continue }
        let text = String(cString: host)
        // Of the many addresses of the new kind only those that stay inside the home and do not change.
        if family == AF_INET ? !text.hasPrefix("169.254.") : (text.hasPrefix("fd") || text.hasPrefix("fc")) && !text.contains("%") { result.append(text) }
    }
    return Array(result.prefix(4))
}

/** Owns everything that must survive the night, and tells the screens what to show. Runs on the main queue. */
final class Engine: ObservableObject, SignalingListener {
    static let shared = Engine()

    @Published private(set) var state = UiState()

    let store = Store()
    let log = EventLog()
    let blobs = Blobs(dir: Store.folder.appendingPathComponent("blobs", isDirectory: true))
    let notices = Notices()
    private lazy var notifier = Notifier(log: log)
    private lazy var home = SmartHome(store: store) { [weak self] in self?.dirty = true }
    /** The screen for adding a browser is open. */
    @Published var addingBrowser = false

    private var signaling: Signaling?
    private var signalingRole: Role?
    private var monitor: Monitor?
    private var pairing: Pairing?
    private var pairingError: PairingState?
    private var relayKeyRejected = false
    private var dirty = true
    private var ticks = 0
    private var timer: Timer?
    private var browser: LanBrowser?
    private let path = NWPathMonitor()
    private var lastPath = ""
    private var farewell = 0
    private var testPlayer: AlarmPlayer?
    private var interrupted = false
    private var observers: [NSObjectProtocol] = []

    private var parent: ParentMonitor? { monitor as? ParentMonitor }
    private var baby: BabyMonitor? { monitor as? BabyMonitor }

    private init() {
        Diag.log("app started, iOS \(UIDevice.current.systemVersion), \(Engine.model)")
        if !store.unreadable {
            let d = store.data
            blobs.keepOnly(Set(d.files.map { $0.id } + d.pairs.map { $0.photo } + [d.settings.babyPhoto]))
        }
        notices.onSilence = { [weak self] in self?.silence() }
        let t = Timer(timeInterval: 0.25, repeats: true) { [weak self] _ in self?.loop() }
        RunLoop.main.add(t, forMode: .common)
        timer = t
        path.pathUpdateHandler = { [weak self] p in
            let now = "\(p.status) \(p.availableInterfaces.map { $0.name })"
            DispatchQueue.main.async {
                guard let s = self, s.lastPath != now else { return }
                let first = s.lastPath.isEmpty
                s.lastPath = now
                if !first { s.onNetworkChange() }
            }
        }
        path.start(queue: DispatchQueue(label: "path"))
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            self?.parent?.nobodyWatches()
            self?.baby?.visible = false
        })
        observers.append(center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            self?.baby?.visible = true
            self?.notices.refresh()
            self?.dirty = true
        })
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt, AVAudioSession.InterruptionType(rawValue: raw) == .ended else { return }
            Diag.log("audio interruption ended")
            self?.restoreAudio()
        })
        observers.append(center.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification, object: nil, queue: .main) { [weak self] _ in
            Diag.log("audio service was reset")
            self?.restoreAudio()
        })
        // The system has ended the app while it was watching, and somebody has opened it again.
        if store.data.running, let role = store.data.role {
            interrupted = true
            startMonitor(role, resumed: true)
        }
        publish()
    }

    private static var model: String {
        var info = utsname()
        uname(&info)
        return withUnsafeBytes(of: &info.machine) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
    }

    private func restoreAudio() {
        guard let role = signalingRole, monitor != nil else { return }
        Rtc.configureSession(role, recording: role == .baby)
        monitor?.onAudioRestored()
    }

    private func loop() {
        ticks += 1
        if let b = baby {
            b.sendLevel()
            dirty = true
        }
        if ticks % 2 == 0 { tick() }
        publish()
    }

    // Start and stop

    func start() {
        guard let role = store.data.role, monitor == nil else { return }
        interrupted = false
        notices.ask()
        startMonitor(role, resumed: false)
    }

    private func startMonitor(_ role: Role, resumed: Bool) {
        if monitor != nil { return }
        Diag.log("start as \(role.rawValue)")
        store.update { $0.running = true }
        notices.starve() // the message about the interruption has done its work
        UIDevice.current.isBatteryMonitoringEnabled = true
        let s = openSignaling(role)
        let changed: () -> Void = { [weak self] in self?.dirty = true }
        let m: Monitor
        if role == .baby { m = BabyMonitor(store: store, signaling: s, log: log, blobs: blobs, notifier: notifier, changed: changed) }
        else { m = ParentMonitor(store: store, signaling: s, log: log, blobs: blobs, notifier: notifier, resumed: resumed,
            online: { [weak self] in self?.path.currentPath.status == .satisfied || !ownAddresses().isEmpty }, changed: changed) }
        monitor = m
        log.add(.started)
        m.start()
        (m as? BabyMonitor)?.visible = UIApplication.shared.applicationState != .background
        addPairs()
        if resumed {
            Diag.log("resumed")
            if let p = m as? ParentMonitor { p.watchdogFired() } else { log.add(.watchdog) }
        }
        dirty = true
    }

    func stop() {
        guard let m = monitor else { return }
        Diag.log("stop")
        m.stop(byUser: true)
        monitor = nil
        interrupted = false
        store.update { $0.running = false }
        log.add(.stopped)
        home.update(nil)
        notices.starve()
        notices.showAlarm([], texts: [], audible: true)
        stopSearching()
        // Leave a moment for the farewell message.
        farewell += 1
        let token = farewell
        let s = signaling
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { [weak self] in
            guard let e = self, e.farewell == token else { return }
            if e.monitor == nil { e.store.data.pairs.forEach { s?.remove($0.id) } }
            e.farewell = 0
            e.closeSignalingIfUnused()
        }
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        dirty = true
    }

    private func openSignaling(_ role: Role) -> Signaling {
        if let s = signaling, signalingRole == role { return s }
        signaling?.close()
        let s = Signaling(queue: .main, role: role, listener: self, transport: .network(announce: role == .baby), known: store.data.otherServers)
        signaling = s
        signalingRole = role
        if role == .baby { s.listen(preferredPort: store.data.lanPort) }
        return s
    }

    private func closeSignalingIfUnused() {
        if monitor != nil || pairing != nil { return }
        stopSearching()
        signaling?.close()
        signaling = nil
        signalingRole = nil
        dirty = true
    }

    private func addPairs() {
        guard let s = signaling, monitor != nil else { return }
        for p in store.data.pairs where p.role == signalingRole { add(s, p) }
    }

    private func add(_ s: Signaling, _ p: StoredPair) {
        guard let key = Data(base64Lenient: p.key) else { return }
        s.add(id: p.id, keys: PairKeys(key), server: p.server, relayKey: p.relayKey.isEmpty ? nil : p.relayKey, lan: p.lan.compactMap(parseHostPort))
    }

    private func stopSearching() {
        browser?.stop()
        browser = nil
    }

    private func tick() {
        let now = monotonicMs()
        let n = ticks / 2
        if let p = pairing {
            let before = p.state
            p.tick()
            if before != p.state { dirty = true }
        }
        monitor?.tick(now)
        if let role = signalingRole, monitor != nil {
            if n % 40 == 1 { if store.data.settings.watchdog { notices.feed(role) } else { notices.starve() } }
            if let p = parent { notices.showAlarm(Set(p.ringing.map { $0.reason }), texts: Set(p.ringing.map { alarmText($0.reason, p.fault($0.source)) }), audible: !Output.muted) }
        }
        if signalingRole == .parent && n % 8 == 0 {
            let searching = pairing != nil || parent?.allConnected == false
            if searching {
                if browser == nil {
                    let b = LanBrowser(queue: .main) { [weak self] found in self?.signaling?.setDiscovered(found) }
                    browser = b
                    b.start()
                }
                signaling?.connectLan(replaceSilent: pairing == nil)
            } else { stopSearching() }
            if parent != nil && n % 120 == 0 { rememberAddresses() }
        }
        if signalingRole == .baby, let port = signaling?.lanPort, port > 0, port != store.data.lanPort { store.update { $0.lanPort = port } }
        if n % 120 == 0 { store.retry() }
        if monitor != nil && state.running { home.update(state) }
    }

    /** So that the phones find each other again even if discovery is blocked by the router. */
    private func rememberAddresses() {
        guard let s = signaling else { return }
        store.update { d in
            d.pairs = d.pairs.map { p in
                let lan = s.lanAddresses(p.id).map { $0.description }.sorted()
                if lan.isEmpty || Set(lan) == Set(p.lan) { return p }
                var p = p
                p.lan = Array(lan.suffix(4))
                return p
            }
        }
    }

    private func onNetworkChange() {
        Diag.log("network changed")
        signaling?.onNetworkChange()
        monitor?.onNetworkChange(monotonicMs())
        if signalingRole == .parent { stopSearching() } // the next tick starts it again
        dirty = true
    }

    // Commands of the user

    func setRole(_ role: Role?) {
        if monitor != nil { return }
        endPairing()
        store.update { $0.role = role; $0.running = false }
        dirty = true
        publish()
    }

    func silence() {
        parent?.silence()
        publish()
    }

    func save(_ settings: Settings) {
        var s = settings
        s.relayKey = s.relayKey.trimmingCharacters(in: .whitespacesAndNewlines)
        s.warnSeconds = min(max(s.warnSeconds, 5), 60)
        s.alarmVolume = min(max(s.alarmVolume, 10), 100)
        s.alarmSeconds = min(max(s.alarmSeconds, max(15, s.warnSeconds)), 300)
        let newKey = s.relayKey != store.data.settings.relayKey
        store.update { $0.settings = s }
        if newKey { useRelayKey() }
        monitor?.onSettings()
        dirty = true
        publish()
    }

    func createInvite() {
        pair(.baby) { s in
            Pairing.asBaby(s, self.store.data.settings, addresses: ownAddresses(), port: s.lanPort ?? 0,
                places: Limits.maxPairs - self.store.data.pairs.filter { $0.role == .baby && !$0.viewer }.count, onPaired: { [weak self] in self?.onPaired($0) })
        }
    }

    func joinInvite(_ code: String) {
        let viewer = store.data.role == .baby // a browser shows its code to the baby phone
        let invite = Invite.decode(code, prefix: viewer ? Invite.watch : Invite.prefix)
        var problem: PairingPhase?
        if invite == nil { problem = .invalid }
        else if invite?.pk.isEmpty == true { problem = .outdated }
        else if wallClockMs() / 1000 > (invite?.exp ?? 0) + 60 { problem = .expired }
        if let p = problem {
            endPairing()
            pairingError = PairingState(phase: p)
        } else if let i = invite, viewer {
            pair(.baby, viewer: true) { s in Pairing.asBabyForViewer(s, self.store.data.settings, i, onPaired: { [weak self] in self?.onPaired($0) }) }
        } else if let i = invite {
            pair(.parent) { s in Pairing.asParent(s, self.store.data.settings, i, onPaired: { [weak self] in self?.onPaired($0) }) }
        }
        dirty = true
        publish()
    }

    func answerPairing(_ accept: Bool) {
        pairing?.answer(accept)
        dirty = true
        publish()
    }

    func endPairing() {
        pairingError = nil
        pairing?.close()
        pairing = nil
        if farewell == 0 { closeSignalingIfUnused() } // otherwise that follows in a moment
        dirty = true
    }

    private func pair(_ role: Role, viewer: Bool = false, _ create: (Signaling) -> Pairing) {
        endPairing()
        if monitor != nil && signalingRole != role { return }
        if store.data.pairs.filter({ $0.role == role && $0.viewer == viewer }).count >= (viewer ? Limits.maxViewers : Limits.maxPairs) {
            pairingError = PairingState(phase: .full)
            return
        }
        pairing = create(openSignaling(role))
        dirty = true
        publish()
    }

    func removePair(_ id: String) {
        store.update { d in d.pairs = d.pairs.filter { $0.id != id } }
        signaling?.remove(id)
        monitor?.onPairsChanged()
        dirty = true
    }

    func setWant(_ id: String, _ want: Want) {
        if let p = parent { p.setWant(id, want) } else {
            store.update { d in d.pairs = d.pairs.map { p in var p = p; if p.id == id { p.want = want }; return p } }
        }
        dirty = true
    }

    func talk(_ id: String, _ on: Bool) { parent?.talk(id, on) }

    func sound(_ id: String, on: Bool, name: String, volume: Int, minutes: Int, file: String = "") {
        parent?.sound(id, on: on, name: name, volume: volume, minutes: minutes, file: file)
    }

    /** No noise alerts until the baby sleeps. */
    func pause(_ id: String, _ on: Bool) {
        parent?.pause(id, on)
        publish()
    }

    /** [percent] 0: off. [minutes] 0: until it is switched off. */
    func light(_ id: String, percent: Int, minutes: Int) { parent?.light(id, percent: percent, minutes: minutes) }
    func testHome() { home.test() }

    func sendFile(_ id: String, _ url: URL) { parent?.sendFile(id, url, name: url.lastPathComponent) }
    func deleteFile(_ id: String, _ file: String) { parent?.deleteFile(id, file) }
    func videoTrack(_ id: String) -> RTCVideoTrack? { parent?.videoTrack(id) }

    /** [id] nil: the own baby of this baby phone, told to all parent phones. [photo]: a small JPEG, nil for none. */
    func setProfile(_ id: String?, name: String, symbol: String, photo: Data?, keepPhoto: Bool) {
        let short = String(name.trimmingCharacters(in: .whitespaces).prefix(40))
        let new = photo.flatMap { blobs.add($0, limit: Limits.maxPhoto) }
        if let id = id {
            store.update { d in
                d.pairs = d.pairs.map { p in
                    var p = p
                    if p.id == id {
                        if !short.isEmpty { p.name = short }
                        p.symbol = symbol
                        p.photo = new ?? (keepPhoto ? p.photo : "")
                        p.ownProfile = true
                    }
                    return p
                }
            }
        } else {
            store.update { d in
                d.settings.babyName = short
                d.settings.babySymbol = symbol
                d.settings.babyPhoto = new ?? (keepPhoto ? d.settings.babyPhoto : "")
            }
        }
        monitor?.onSettings()
        dirty = true
        publish()
    }

    func testReach(_ channel: Channel) {
        notifier.send(store.data.settings.reach, text: L("reach_test_text", store.data.settings.deviceName), only: channel) { [weak self] _ in
            self?.dirty = true
            self?.publish()
        }
    }

    func testAlarm(_ on: Bool) {
        if let p = parent { return p.testAlarm(on) }
        testPlayer?.stop()
        testPlayer = nil
        if !on { return }
        let player = AlarmPlayer()
        testPlayer = player
        try? AVAudioSession.sharedInstance().setCategory(.playback)
        try? AVAudioSession.sharedInstance().setActive(true)
        player.play(.alarm, settings: store.data.settings, gradually: false)
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in
            player.stop()
            if self?.testPlayer === player { self?.testPlayer = nil }
        }
    }

    /**
     * The key from the settings also counts for phones that are already paired.
     * It must never go to a server that it was not meant for.
     */
    private func useRelayKey() {
        relayKeyRejected = false
        let key = store.data.settings.relayKey
        guard let role = store.data.role else { return }
        let own = store.data.pairs.filter { $0.role == role && !$0.server.isEmpty }
        // On a parent phone the baby phone decides about the server.
        let servers = Set(own.map { $0.server })
        let server = role == .parent && servers.count == 1 ? servers.first! : store.data.settings.server
        let ids = Set(own.filter { $0.server == server }.map { $0.id })
        store.update { d in d.pairs = d.pairs.map { p in var p = p; if ids.contains(p.id) { p.relayKey = key }; return p } }
        if monitor != nil { ids.forEach { signaling?.setRelayKey($0, key.isEmpty ? nil : key) } }
    }

    private func onPaired(_ new: StoredPair) {
        let s = store.data.settings
        var pair = new
        if pair.relayKey.isEmpty && !pair.server.isEmpty && pair.server == s.server { pair.relayKey = s.relayKey }
        store.update { d in d.pairs = d.pairs.filter { $0.id != pair.id } + [pair] }
        log.add(.paired, pair.name)
        if monitor != nil, let sig = signaling { add(sig, pair) }
        monitor?.onPairsChanged()
        dirty = true
    }

    // SignalingListener

    func onSignal(id: String, signal: Signal) {
        dirty = true
        if id == Pairing.id { pairing?.onSignal(signal) } else { monitor?.onSignal(id: id, signal: signal) }
    }

    func onReachable(id: String) {
        dirty = true
        if id == Pairing.id { pairing?.onReachable() } else { monitor?.onReachable(id: id) }
    }

    func onStateChanged() {
        dirty = true
        monitor?.onIceServers()
    }

    func onOtherServers(url: String, others: [String]) {
        Diag.log("\(others.count) other servers")
        store.update { $0.otherServers[url] = others }
    }

    func onServerError(url: String, code: String, id: String?) {
        Diag.log("server says: \(code)")
        if code == "bad-relay-key" { relayKeyRejected = true }
        if code == "replaced" && id == Pairing.id { pairing?.onReplaced() }
        dirty = true
    }

    // User interface

    private func publish() {
        if !dirty { return }
        dirty = false
        let d = store.data
        let s = signaling
        let own = d.pairs.filter { $0.role == d.role && !$0.server.isEmpty }
        var new = UiState()
        new.role = d.role
        new.running = monitor != nil
        new.settings = d.settings
        new.pairs = d.pairs.map { PairInfo(id: $0.id, name: $0.name, role: $0.role, server: $0.server, hasRelayKey: !$0.relayKey.isEmpty, want: $0.want, symbol: $0.symbol, photo: $0.photo, viewer: $0.viewer) }
        new.reached = notifier.results
        new.homeBroker = home.broker
        new.homeWebhook = home.webhook
        new.pairing = pairing?.state ?? pairingError
        new.relayKeyRejected = relayKeyRejected && !own.contains { s?.keyAccepted($0.id) == true }
        if let s = s, monitor != nil, !own.isEmpty { new.serverConnected = own.allSatisfy { s.serverConnected($0.id) } }
        new.relayAvailable = own.contains { s?.hasRelay($0.id) == true }
        new.relayPaused = own.contains { s?.relayPaused($0.id) == true }
        new.relayMissing = !relayKeyRejected && own.contains { !$0.relayKey.isEmpty && s?.relayOffered($0.id) == false }
        new.interrupted = interrupted
        monitor?.fill(&new)
        if new != state { state = new }
    }

    /** The parents have seen that the night was interrupted. */
    func confirmInterrupted() {
        interrupted = false
        dirty = true
        publish()
    }
}
