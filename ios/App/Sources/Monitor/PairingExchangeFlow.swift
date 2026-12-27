import Foundation

/** Exchanges the permanent key between two phones, see PROTOCOL.md. Time is wall clock time, because the code has an expiry date. */
final class Pairing {
    /** Identifies the pairing among the peers of [Signaling]. */
    static let id = "pairing"

    /** A parent phone that has scanned the code. Several may do so at the same time. */
    private final class Request {
        let key: String, sid: String, name: String, compare: String
        var reply: Signal?
        init(key: String, sid: String, name: String, compare: String) { self.key = key; self.sid = sid; self.name = name; self.compare = compare }
    }

    private let role: Role
    private let invite: Invite
    private let signaling: Signaling
    private let settings: Settings
    private let exchange: PairingExchange
    /** How many phones may still be added. */
    private let places: Int
    /** The other side is a browser that only watches. This baby phone has scanned its code. */
    private let viewer: Bool
    private let onPaired: (StoredPair) -> Void
    private let sequence = SignalSequence()
    private let sid = Crypto.randomId()
    /** Baby phone: in the order in which they came. */
    private var requests: [Request] = []
    private var asking: Request?
    private var ticks = 0
    private let startedAt = wallClockMs()
    private(set) var state: PairingState

    private init(role: Role, invite: Invite, signaling: Signaling, settings: Settings, exchange: PairingExchange, places: Int, viewer: Bool = false,
                 onPaired: @escaping (StoredPair) -> Void) {
        self.role = role
        self.invite = invite
        self.signaling = signaling
        self.settings = settings
        self.exchange = exchange
        self.places = places
        self.viewer = viewer
        self.onPaired = onPaired
        let shows = role == .baby && !viewer
        state = PairingState(phase: shows ? .showCode : .searching, code: shows ? invite.encode() : "", peerName: invite.name,
            compare: role == .parent ? comparisonCode(secret: invite.secret, babyFingerprint: invite.pk, parentPublicKey: exchange.publicKey) : "")
    }

    static func asBaby(_ signaling: Signaling, _ settings: Settings, addresses: [String], port: Int, places: Int, onPaired: @escaping (StoredPair) -> Void) -> Pairing {
        var invite = Invite.create(name: settings.deviceName, server: settings.server, relayKey: settings.relayKey.isEmpty ? nil : settings.relayKey,
            lan: port > 0 ? addresses.map { $0.contains(":") ? "[\($0)]:\(port)" : "\($0):\(port)" } : [], nowSeconds: wallClockMs() / 1000)
        let exchange = PairingExchange(secret: invite.secret)
        invite.pk = fingerprint(exchange.publicKey)
        signaling.add(id: id, keys: PairKeys(invite.secret), server: invite.server, relayKey: invite.relayKey)
        return Pairing(role: .baby, invite: invite, signaling: signaling, settings: settings, exchange: exchange, places: places, onPaired: onPaired)
    }

    static func asParent(_ signaling: Signaling, _ settings: Settings, _ invite: Invite, onPaired: @escaping (StoredPair) -> Void) -> Pairing {
        let pairing = Pairing(role: .parent, invite: invite, signaling: signaling, settings: settings, exchange: PairingExchange(secret: invite.secret), places: 1, onPaired: onPaired)
        signaling.add(id: id, keys: PairKeys(invite.secret), server: invite.server, relayKey: invite.relayKey, lan: invite.lan.prefix(8).compactMap(parseHostPort))
        return pairing
    }

    /** Baby phone: lets the browser that shows this code watch. */
    static func asBabyForViewer(_ signaling: Signaling, _ settings: Settings, _ invite: Invite, onPaired: @escaping (StoredPair) -> Void) -> Pairing {
        signaling.add(id: id, keys: PairKeys(invite.secret), server: invite.server, relayKey: nil)
        return Pairing(role: .baby, invite: invite, signaling: signaling, settings: settings, exchange: PairingExchange(secret: invite.secret), places: 1, viewer: true, onPaired: onPaired)
    }

    private static func clean(_ name: String?) -> String {
        let n = String((name ?? "").unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) }.map(Character.init))
            .trimmingCharacters(in: .whitespaces).prefix(40)
        return n.isEmpty ? "?" : String(n)
    }

    private func signal(_ kind: String) -> Signal {
        var s = Signal.make(kind, sid: sid, to: nil)
        s.name = settings.deviceName
        s.pub = exchange.publicKey
        return s
    }

    private func send(_ signal: Signal) { signaling.send(Pairing.id, sequence.number(signal)) }

    func onReachable() {
        if role == .parent && state.phase == .searching {
            state.phase = .waitConfirm
            send(signal(Signal.pairRequest))
        }
    }

    func onSignal(_ signal: Signal) {
        switch signal.k {
        case Signal.pairRequest:
            if viewer { return onViewer(signal) }
            guard role == .baby, let key = signal.pub else { return }
            if let known = requests.first(where: { $0.key == key }) {
                if let reply = known.reply { send(reply) } // our answer was lost
            } else if requests.count < places && wallClockMs() / 1000 <= invite.exp + 60 {
                if !signal.compatible {
                    if requests.isEmpty { finish(.outdated) }
                    return
                }
                requests.append(Request(key: key, sid: signal.sid, name: Pairing.clean(signal.name),
                    compare: comparisonCode(secret: invite.secret, babyFingerprint: invite.pk, parentPublicKey: key)))
                if asking == nil { askNext() }
            }
        // Somebody with a photo of the code could answer, too, but does not have the key of the baby phone.
        // [Signal.to] is missing in answers of older versions, which know one parent phone only.
        case Signal.pairOk:
            guard role == .parent, !finished, signal.to == nil || signal.to == sid, let pub = signal.pub, fingerprint(pub) == invite.pk else { return }
            if !signal.compatible { finish(.outdated) } else { save(pub, Pairing.clean(signal.name)) }
        case Signal.pairNo:
            if role == .parent && !finished && (signal.to == nil || signal.to == sid) { finish(.refused) }
        default: break
        }
    }

    /** The key belongs to the screen that the user has just scanned, so there are no digits to compare. */
    private func onViewer(_ signal: Signal) {
        guard let key = signal.pub, fingerprint(key) == invite.pk else { return }
        if let known = requests.first(where: { $0.key == key }) {
            if let reply = known.reply { send(reply) }
        } else if !finished {
            if !signal.compatible { return finish(.outdated) }
            let request = Request(key: key, sid: signal.sid, name: Pairing.clean(signal.name), compare: "")
            var reply = self.signal(Signal.pairOk)
            reply.to = signal.sid
            request.reply = reply
            requests.append(request)
            save(key, request.name)
            if state.phase == .done { send(reply) }
        }
    }

    /** The user of the baby phone has decided. */
    func answer(_ accept: Bool) {
        guard let request = asking else { return }
        var reply = signal(accept ? Signal.pairOk : Signal.pairNo)
        reply.to = request.sid
        reply = sequence.number(reply)
        request.reply = reply
        signaling.send(Pairing.id, reply)
        if accept { save(request.key, request.name) } else { finish(.refused) }
        askNext()
    }

    private func askNext() {
        asking = requests.first { $0.reply == nil }
        if let next = asking {
            state.phase = .confirm
            state.peerName = next.name
            state.compare = next.compare
        }
    }

    private func save(_ publicKey: String, _ name: String) {
        guard let key = exchange.pairKey(publicKey) else { return finish(.invalid) }
        onPaired(StoredPair(id: Crypto.hkdf(key, "sf1 pair-id").prefix(8).hex, name: name, role: role, key: key.base64, server: invite.server,
            relayKey: invite.relayKey ?? "", lan: role == .parent ? Array(invite.lan.prefix(8)) : [], viewer: viewer))
        finish(.done)
    }

    private func finish(_ phase: PairingPhase) {
        state.phase = phase
        state.code = ""
    }

    private var finished: Bool { ![PairingPhase.showCode, .confirm, .searching, .waitConfirm].contains(state.phase) }

    /** Twice per second. */
    func tick() {
        if finished { return }
        let now = wallClockMs()
        switch state.phase {
        case .showCode: if now / 1000 > invite.exp { finish(.expired) }
        case .searching, .waitConfirm:
            if now - startedAt > (Invite.lifetimeSeconds + 60) * 1000 { finish(.expired) } else if !viewer {
                ticks += 1
                if ticks % 4 == 0 {
                    signaling.connectLan()
                    signaling.joinAgain(Pairing.id)
                    send(signal(Signal.pairRequest))
                }
            }
        default: break
        }
    }

    /** Another device has taken the baby phone's place on the server: someone with the code is trying to get in between. */
    func onReplaced() {
        if role == .baby && !viewer && !finished { finish(.invalid) }
    }

    func close() { signaling.remove(Pairing.id) }
}
