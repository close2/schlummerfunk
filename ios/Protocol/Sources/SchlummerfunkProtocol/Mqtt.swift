import Foundation
#if canImport(Network)
import Network
#endif

/** Address of an MQTT broker as the user enters it: "homeassistant.local", "192.0.2.7:1884" or "mqtts://example.org". */
struct Broker: Equatable {
    var host: String
    var port: Int
    var tls: Bool

    static func parse(_ text: String) -> Broker? {
        var rest = text
        var tls = false
        if let r = text.range(of: "://") {
            switch text[..<r.lowerBound].lowercased() {
            case "mqtt", "tcp": break
            case "mqtts", "ssl", "tls": tls = true
            default: return nil
            }
            rest = String(text[r.upperBound...])
        }
        while rest.hasSuffix("/") { rest.removeLast() }
        guard rest.range(of: #"^(\[[0-9a-fA-F:.%]+\]|[A-Za-z0-9._-]{1,253})(:[0-9]{1,5})?\z"#, options: .regularExpression) != nil else { return nil }
        var port = tls ? 8883 : 1883
        if !rest.hasSuffix("]"), let colon = rest.lastIndex(of: ":") {
            guard let p = Int(rest[rest.index(after: colon)...]) else { return nil }
            port = p
            rest = String(rest[..<colon])
        }
        guard (1...65535).contains(port) else { return nil }
        return Broker(host: rest.trimmingCharacters(in: CharacterSet(charactersIn: "[]")), port: port, tls: tls)
    }
}

/** The few packets of MQTT 3.1.1 that are needed to tell something. */
struct MqttPacket {
    private var bytes = Data()

    private mutating func short(_ v: Int) { bytes.append(contentsOf: [UInt8(v >> 8 & 0xff), UInt8(v & 0xff)]) }
    private mutating func text(_ v: String) {
        let d = Data(v.utf8).prefix(65535)
        short(d.count)
        bytes.append(d)
    }

    private func packet(_ type: UInt8) -> Data {
        var head = Data([type])
        var size = bytes.count
        repeat {
            let low = UInt8(size % 128)
            size /= 128
            head.append(size > 0 ? low | 0x80 : low)
        } while size > 0
        return head + bytes
    }

    /** The broker says "offline" about `aliveTopic` when this phone is suddenly gone. */
    static func connect(clientId: String, user: String, password: String, aliveTopic: String, keepAlive: Int) -> Data {
        let secret = !user.isEmpty && !password.isEmpty
        var p = MqttPacket()
        p.text("MQTT")
        p.bytes.append(4)
        p.bytes.append(0x02 | 0x04 | 0x20 | (user.isEmpty ? 0 : 0x80) | (secret ? 0x40 : 0))
        p.short(keepAlive)
        p.text(clientId)
        p.text(aliveTopic)
        p.text("offline")
        if !user.isEmpty { p.text(user) }
        if secret { p.text(password) }
        return p.packet(0x10)
    }

    /** The broker keeps the message for everybody who asks later. */
    static func publish(_ topic: String, _ payload: String) -> Data {
        var p = MqttPacket()
        p.text(topic)
        p.bytes.append(Data(payload.utf8))
        return p.packet(0x31)
    }

    static let ping = Data([0xC0, 0]), bye = Data([0xE0, 0])
}

#if canImport(Network)
/**
 * Tells an MQTT 3.1.1 broker the latest state of some topics. It only sends: it subscribes to nothing, so nobody can control the
 * phone this way. After an interruption the broker gets everything again. `aliveTopic` says "online" or, also if this phone is
 * suddenly gone, "offline". Everything happens on `queue`, and must be called there.
 */
final class Mqtt {
    enum State { case connecting, connected, refused, unreachable }

    private let broker: Broker
    private let hello: Data
    private let aliveTopic: String
    private let pingMs: Int
    private let retryMs: Int
    private let queue: DispatchQueue
    private let onState: (State) -> Void
    private var topics: [String: String] = [:]
    private var order: [String] = []
    private var connection: NWConnection?
    /** Every connection and every pause has a number, so that late answers to an old one are recognised. */
    private var run = 0
    private var failures = 0
    private var connected = false
    private var waitsForPong = false
    private var closed = false
    private var buffer = Data()

    init(_ broker: Broker, user: String, password: String, clientId: String, aliveTopic: String, queue: DispatchQueue, pingMs: Int = 20_000, retryMs: Int = 5_000,
         onState: @escaping (State) -> Void) {
        self.broker = broker
        self.aliveTopic = aliveTopic
        self.queue = queue
        self.pingMs = pingMs
        self.retryMs = retryMs
        self.onState = onState
        hello = MqttPacket.connect(clientId: clientId, user: user, password: password, aliveTopic: aliveTopic, keepAlive: 60)
        queue.async { [weak self] in self?.connect() }
    }

    func publish(_ topic: String, _ payload: String) {
        if closed || topics[topic] == payload { return }
        if topics.updateValue(payload, forKey: topic) == nil { order.append(topic) }
        if connected { send(MqttPacket.publish(topic, payload)) }
    }

    /** Says goodbye if there is a connection, and does not wait for it. */
    func close() {
        if closed { return }
        closed = true
        run += 1
        guard let c = connection else { return }
        connection = nil
        c.stateUpdateHandler = nil
        if !connected { return c.cancel() }
        c.send(content: MqttPacket.publish(aliveTopic, "offline") + MqttPacket.bye, completion: .contentProcessed { _ in c.cancel() })
        queue.asyncAfter(deadline: .now() + 3) { c.cancel() }
    }

    /** Does something later, unless this connection or pause is over by then. */
    private func after(_ ms: Int, _ block: @escaping (Mqtt) -> Void) {
        let mine = run
        queue.asyncAfter(deadline: .now() + .milliseconds(ms)) { [weak self] in
            if let s = self, s.run == mine, !s.closed { block(s) }
        }
    }

    private func connect() {
        guard !closed, let port = NWEndpoint.Port(rawValue: UInt16(broker.port)) else { return }
        run += 1
        let mine = run
        buffer = Data()
        waitsForPong = false
        onState(.connecting)
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        let p = NWParameters(tls: broker.tls ? NWProtocolTLS.Options() : nil, tcp: tcp) // checks the name in the certificate
        p.preferNoProxies = true
        let c = NWConnection(host: NWEndpoint.Host(broker.host), port: port, using: p)
        connection = c
        c.stateUpdateHandler = { [weak self] state in
            guard let s = self, s.run == mine, !s.closed else { return }
            switch state {
            case .ready:
                s.send(s.hello)
                s.receive()
            case .failed, .cancelled, .waiting: s.lost(.unreachable)
            default: break
            }
        }
        after(10_000) { if !$0.connected { $0.lost(.unreachable) } }
        c.start(queue: queue)
    }

    private func lost(_ state: State) {
        connection?.stateUpdateHandler = nil
        connection?.cancel()
        connection = nil
        run += 1
        failures = connected ? 0 : failures + 1
        connected = false
        onState(state)
        after(retryMs << min(failures, 6)) { $0.connect() }
    }

    private func send(_ data: Data) {
        let mine = run
        connection?.send(content: data, completion: .contentProcessed { [weak self] error in
            if error != nil, let s = self, s.run == mine, !s.closed { s.lost(.unreachable) }
        })
    }

    private func receive() {
        let mine = run
        connection?.receive(minimumIncompleteLength: 1, maximumLength: 1024) { [weak self] data, _, complete, error in
            guard let s = self, s.run == mine, !s.closed else { return }
            if let d = data { s.buffer.append(d) }
            while s.buffer.count >= 2 {
                let b = Array(s.buffer)
                let size = Int(b[1])
                if size > 127 { return s.lost(.unreachable) } // answers to what is sent here are tiny
                if b.count < 2 + size { break }
                s.buffer = Data(b[(2 + size)...])
                s.onPacket(b[0] & 0xf0, Array(b[2..<(2 + size)]))
                if s.run != mine || s.closed { return }
            }
            if complete || error != nil { s.lost(.unreachable) } else { s.receive() }
        }
    }

    private func onPacket(_ type: UInt8, _ body: [UInt8]) {
        if !connected {
            if type != 0x20 || body.count != 2 { return lost(.unreachable) } // no broker
            if body[1] != 0 { return lost(.refused) }
            connected = true
            onState(.connected)
            send(MqttPacket.publish(aliveTopic, "online"))
            for topic in order { if let payload = topics[topic] { send(MqttPacket.publish(topic, payload)) } }
            after(pingMs) { $0.ping() }
        } else if type == 0xD0 { waitsForPong = false } else { lost(.unreachable) }
    }

    /** A dead connection is noticed at the next ping, long before the system gives up. */
    private func ping() {
        if waitsForPong { return lost(.unreachable) }
        waitsForPong = true
        send(MqttPacket.ping)
        after(pingMs) { $0.ping() }
    }
}
#endif
