#if canImport(Network)
import Foundation
import Network

let LAN_SERVICE_TYPE = "_sfk1._tcp"
private let maxLine = 64 * 1024
private let readTimeoutMs: Int64 = 90_000
private let pingMs: Int64 = 25_000

private func tcpParameters() -> NWParameters {
    let tcp = NWProtocolTCP.Options()
    tcp.noDelay = true
    let p = NWParameters(tls: nil, tcp: tcp)
    p.includePeerToPeer = false
    p.preferNoProxies = true
    return p
}

/** One JSON object per line over TCP. Everything happens on `queue`. */
final class LineConnection {
    let connection: NWConnection
    private let queue: DispatchQueue
    private var buffer = Data()
    /** Lines that the system has not sent yet. */
    private(set) var pending = 0
    private var closed = false
    private var lastSent = monotonicMs()
    private var lastRead = monotonicMs()
    private var timer: DispatchSourceTimer?
    /** If set: the connection ends at this time (monotonic milliseconds). */
    var deadline: Int64?
    var onReady: (() -> Void)?
    var onFrame: ((Frame) -> Void)?
    var onClosed: (() -> Void)?

    init(_ connection: NWConnection, queue: DispatchQueue) {
        self.connection = connection
        self.queue = queue
    }

    func start() {
        connection.stateUpdateHandler = { [weak self] state in
            guard let self = self, !self.closed else { return }
            switch state {
            case .ready:
                self.onReady?()
                self.receive()
            case .failed, .cancelled, .waiting: self.close() // waiting: nobody is there. The owner tries again.
            default: break
            }
        }
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + .milliseconds(250), repeating: .milliseconds(250))
        t.setEventHandler { [weak self] in self?.tick() }
        timer = t
        t.resume()
        connection.start(queue: queue)
    }

    private func tick() {
        let now = monotonicMs()
        if let d = deadline, now > d { return close() }
        if now - lastRead > readTimeoutMs { return close() }
        if connection.state == .ready && now - lastSent >= pingMs { send(Frame(t: "ping")) }
    }

    private func receive() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 16 * 1024) { [weak self] data, _, complete, error in
            guard let self = self, !self.closed else { return }
            if let data = data, !data.isEmpty {
                self.lastRead = monotonicMs()
                self.buffer.append(data)
                while !self.closed, let end = self.buffer.firstIndex(of: 0x0a) {
                    let line = self.buffer.subdata(in: self.buffer.startIndex..<end)
                    self.buffer.removeSubrange(self.buffer.startIndex...end)
                    if line.count > maxLine { return self.close() }
                    self.onFrame?(Frame.decode(String(decoding: line, as: UTF8.self)) ?? Frame())
                }
                if self.buffer.count > maxLine { return self.close() }
            }
            if complete || error != nil { return self.close() }
            self.receive()
        }
    }

    func send(_ frame: Frame) {
        if closed { return }
        pending += 1
        if pending > 200 { return close() } // the other side does not read
        lastSent = monotonicMs()
        connection.send(content: Data((frame.encode() + "\n").utf8), completion: .contentProcessed { [weak self] error in
            guard let self = self else { return }
            self.pending -= 1
            if error != nil { self.close() }
        })
    }

    var isClosed: Bool { closed }

    func close() {
        if closed { return }
        closed = true
        timer?.cancel()
        timer = nil
        connection.stateUpdateHandler = nil
        connection.cancel()
        let done = onClosed
        onReady = nil
        onFrame = nil
        onClosed = nil
        done?()
    }
}

/** The baby phone's side of the LAN connection. Announces itself by DNS-SD if `announce` is set. */
final class LanServer: LanServerLike {
    private static let maxConnections = 24
    private static let maxUnprovenPerAddress = 4

    private final class Guest {
        let line: LineConnection
        let address: NWEndpoint.Host?
        let number: Int
        var topic = ""
        var proven = false
        init(_ line: LineConnection, _ address: NWEndpoint.Host?, _ number: Int) { self.line = line; self.address = address; self.number = number }
    }

    private let queue: DispatchQueue
    private let announce: Bool
    private let knowsTopic: (String) -> Bool
    private let accept: (String, String) -> Bool
    private let onJoined: (String) -> Void
    private let firstMessageMs: Int64
    private var listener: NWListener?
    private var guests: [ObjectIdentifier: Guest] = [:]
    private var served = 0
    private var closed = false
    /** 0 until the system has opened it. */
    private(set) var port = 0

    /** `firstMessageMs` is shorter in tests. */
    init(queue: DispatchQueue, preferredPort: Int, announce: Bool, knowsTopic: @escaping (String) -> Bool, accept: @escaping (String, String) -> Bool,
         onJoined: @escaping (String) -> Void, firstMessageMs: Int64 = 5_000) {
        self.queue = queue
        self.announce = announce
        self.knowsTopic = knowsTopic
        self.accept = accept
        self.onJoined = onJoined
        self.firstMessageMs = firstMessageMs
        open(preferredPort)
    }

    private func open(_ wanted: Int) {
        let p = tcpParameters()
        p.allowLocalEndpointReuse = true
        let chosen = (1...65535).contains(wanted) ? NWEndpoint.Port(rawValue: UInt16(wanted)) ?? .any : .any
        guard let l = try? NWListener(using: p, on: chosen) else {
            if wanted != 0 { open(0) }
            return
        }
        listener = l
        if announce { l.service = NWListener.Service(name: Crypto.randomId(), type: LAN_SERVICE_TYPE) }
        l.newConnectionHandler = { [weak self] c in self?.serve(c) }
        l.stateUpdateHandler = { [weak self, weak l] state in
            guard let self = self, let l = l, self.listener === l, !self.closed else { return }
            switch state {
            case .ready: self.port = Int(l.port?.rawValue ?? 0)
            case .failed:
                // Taken by somebody else: any other port will do, the parent phones find it again.
                l.cancel()
                self.listener = nil
                self.port = 0
                self.queue.asyncAfter(deadline: .now() + (wanted == 0 ? 2 : 0)) { [weak self] in
                    if let self = self, !self.closed, self.listener == nil { self.open(0) }
                }
            default: break
            }
        }
        l.start(queue: queue)
    }

    private func serve(_ connection: NWConnection) {
        if closed { return connection.cancel() }
        var address: NWEndpoint.Host?
        if case .hostPort(let host, _) = connection.endpoint { address = host }
        // Strangers must not lock out a paired phone, so the oldest one that has not proven that it knows the key makes room.
        let strangers = guests.values.filter { !$0.proven }.sorted { $0.number < $1.number }
        let same = strangers.filter { $0.address == address }
        if same.count >= LanServer.maxUnprovenPerAddress { same[0].line.close() }
        if guests.count >= LanServer.maxConnections {
            guard let oldest = strangers.first(where: { !$0.line.isClosed }) else { return connection.cancel() }
            oldest.line.close()
        }
        served += 1
        let line = LineConnection(connection, queue: queue)
        let guest = Guest(line, address, served)
        let id = ObjectIdentifier(guest)
        guests[id] = guest
        line.deadline = monotonicMs() + firstMessageMs
        line.onClosed = { [weak self] in self?.guests[id] = nil }
        line.onFrame = { [weak self, weak guest] frame in
            guard let self = self, let guest = guest else { return }
            switch frame.t {
            case "join":
                guard let topic = frame.topic, self.knowsTopic(topic) else { return guest.line.close() }
                guest.topic = topic
                self.onJoined(topic)
            case "msg":
                guard !guest.topic.isEmpty, let data = frame.data, self.accept(guest.topic, data) else { return guest.line.close() }
                if !guest.proven {
                    guest.proven = true
                    guest.line.deadline = nil
                }
            default: break
            }
        }
        line.start()
    }

    func send(topic: String, data: String, late: Bool) {
        for g in guests.values where g.topic == topic && (late || g.line.pending < 5) { g.line.send(Frame(t: "msg", topic: topic, data: data)) }
    }

    func disconnect(topic: String) {
        for g in Array(guests.values) where g.topic == topic { g.line.close() }
    }

    func close() {
        closed = true
        listener?.cancel()
        listener = nil
        Array(guests.values).forEach { $0.line.close() }
    }
}

/** The parent phone's side. One attempt; the owner creates a new one to try again. */
final class LanClient: LanClientLike {
    let address: LanAddress
    private(set) var resolved: HostPort?
    private let topic: String
    private let line: LineConnection
    private let onConnected: (LanClientLike) -> Void
    private let onMessage: (LanClientLike, String) -> Void
    private let onClosed: (LanClientLike) -> Void
    private var askedAt: Int64 = 0

    init(queue: DispatchQueue, address: LanAddress, topic: String, onConnected: @escaping (LanClientLike) -> Void,
         onMessage: @escaping (LanClientLike, String) -> Void, onClosed: @escaping (LanClientLike) -> Void) {
        self.address = address
        self.topic = topic
        self.onConnected = onConnected
        self.onMessage = onMessage
        self.onClosed = onClosed
        let endpoint: NWEndpoint
        switch address {
        case .host(let a): endpoint = .hostPort(host: NWEndpoint.Host(a.host), port: NWEndpoint.Port(rawValue: UInt16(a.port)) ?? .any)
        case .service(let name, let type, let domain): endpoint = .service(name: name, type: type, domain: domain, interface: nil)
        }
        line = LineConnection(NWConnection(to: endpoint, using: tcpParameters()), queue: queue)
    }

    func unansweredMs() -> Int64 { askedAt == 0 ? 0 : monotonicMs() - askedAt }

    func start() {
        line.deadline = monotonicMs() + 3_000
        line.onReady = { [weak self] in
            guard let self = self else { return }
            self.line.deadline = nil
            if case .hostPort(let host, let port)? = self.line.connection.currentPath?.remoteEndpoint {
                let name: String
                switch host {
                case .ipv4(let a): name = "\(a)"
                case .ipv6(let a): name = "\(a)"
                default: name = ""
                }
                self.resolved = parseHostPort(HostPort(host: name, port: Int(port.rawValue)).description)
            }
            self.line.send(Frame(t: "join", topic: self.topic, role: Role.parent.wire))
            self.onConnected(self)
        }
        line.onFrame = { [weak self] frame in
            guard let self = self, frame.t == "msg", frame.topic == self.topic, let data = frame.data else { return }
            self.askedAt = 0
            self.onMessage(self, data)
        }
        line.onClosed = { [weak self] in
            if let self = self { self.onClosed(self) }
        }
        line.start()
    }

    func send(_ data: String, answer: Bool) {
        if line.isClosed || line.connection.state != .ready { return }
        if answer && askedAt == 0 { askedAt = monotonicMs() }
        line.send(Frame(t: "msg", topic: topic, data: data))
    }

    func close() { line.close() }
}

/** Finds baby phones in the local network. */
final class LanBrowser {
    private let queue: DispatchQueue
    private let onFound: (Set<LanAddress>) -> Void
    private var browser: NWBrowser?

    init(queue: DispatchQueue, onFound: @escaping (Set<LanAddress>) -> Void) {
        self.queue = queue
        self.onFound = onFound
    }

    func start() {
        stop()
        let p = NWParameters()
        p.includePeerToPeer = false
        let b = NWBrowser(for: .bonjour(type: LAN_SERVICE_TYPE, domain: nil), using: p)
        browser = b
        b.browseResultsChangedHandler = { [weak self] results, _ in
            var found = Set<LanAddress>()
            for r in results {
                if case .service(let name, let type, let domain, _) = r.endpoint { found.insert(.service(name: name, type: type, domain: domain)) }
            }
            self?.onFound(found)
        }
        b.stateUpdateHandler = { [weak self, weak b] state in
            // For example the permission for the local network is missing. Asking again later costs nothing.
            if case .failed = state, let self = self, let b = b, self.browser === b {
                b.cancel()
                self.browser = nil
                self.queue.asyncAfter(deadline: .now() + 10) { [weak self] in
                    if let self = self, self.browser == nil { self.start() }
                }
            }
        }
        b.start(queue: queue)
    }

    func stop() {
        browser?.cancel()
        browser = nil
    }
}

extension LanTransport {
    /** The real local network. `announce`: baby phones can be found by DNS-SD. */
    static func network(announce: Bool) -> LanTransport {
        LanTransport(server: { queue, port, knows, accept, joined in
            LanServer(queue: queue, preferredPort: port, announce: announce, knowsTopic: knows, accept: accept, onJoined: joined)
        }, client: { queue, address, topic, connected, message, closed in
            LanClient(queue: queue, address: address, topic: topic, onConnected: connected, onMessage: message, onClosed: closed)
        })
    }
}
#endif
