import Foundation
#if canImport(Network)
import Network
#endif
import XCTest
@testable import SchlummerfunkProtocol

final class HomeTests: XCTestCase {
    func testBrokerAddresses() {
        XCTAssertEqual(Broker(host: "homeassistant.local", port: 1883, tls: false), Broker.parse("homeassistant.local"))
        XCTAssertEqual(Broker(host: "192.0.2.7", port: 1884, tls: false), Broker.parse("192.0.2.7:1884"))
        XCTAssertEqual(Broker(host: "example.org", port: 8883, tls: true), Broker.parse("mqtts://example.org/"))
        XCTAssertEqual(Broker(host: "fd00::1", port: 1883, tls: false), Broker.parse("mqtt://[fd00::1]:1883"))
        XCTAssertEqual(Broker(host: "fd00::1", port: 1883, tls: false), Broker.parse("[fd00::1]"))
        for bad in ["", "http://example.org", "a b", "example.org:99999", "user@example.org", "example.org:0", "example.org\n"] { XCTAssertNil(Broker.parse(bad), bad) }
    }

    func testMqttPackets() {
        XCTAssertEqual("101c00044d51545404e6003c000269640005616c69766500076f66666c696e6500026d650006736563726574".dropFirst(4),
            MqttPacket.connect(clientId: "id", user: "me", password: "secret", aliveTopic: "alive", keepAlive: 60).hex.dropFirst(4))
        XCTAssertEqual("31040001" + "61" + "31", MqttPacket.publish("a", "1").hex)
        let long = MqttPacket.publish("b", String(repeating: "ä", count: 3000))
        XCTAssertEqual([0x31, 0xF3, 0x2E], Array(long.prefix(3))) // 6003 = 0x73 + 0x2E * 128
        XCTAssertEqual(6006, long.count)
    }

    func testHomeAssistantFindsTheSensors() throws {
        let state = HomeState(id: "x1", name: "Mia & \"Tom\"", noise: true, battery: 80)
        let topics = Dictionary(uniqueKeysWithValues: HomeAssistant.discovery(state, phone: "p1").map { ($0.topic, $0.text) })
        XCTAssertEqual(6, topics.count)
        let noise = try XCTUnwrap(Http.json(topics["homeassistant/binary_sensor/schlummerfunk_x1/noise/config"] ?? ""))
        XCTAssertEqual("schlummerfunk/x1/state", noise.text("state_topic")); XCTAssertEqual("schlummerfunk/p1/alive", noise.text("availability_topic"))
        XCTAssertEqual("sound", noise.text("device_class")); XCTAssertEqual("schlummerfunk_mia_tom_noise", noise.text("object_id"))
        XCTAssertEqual("{{ 'ON' if value_json.noise else 'OFF' }}", noise.text("value_template"))
        XCTAssertEqual("Mia & \"Tom\"", (noise["device"] as? [String: Any])?.text("name"))
        XCTAssertEqual(#"{"battery":80,"charging":null,"listening":false,"motion":false,"noise":true,"problem":"none"}"#, state.json)
        XCTAssertEqual("baby_hot", HomeState.name(.babyHot)); XCTAssertEqual("microphone", HomeState.name(.microphone))
    }

    func testEventsForChangesOnly() throws {
        let calm = HomeState(id: "x", name: "Mia", listening: true, battery: 80, charging: true)
        func change(_ f: (inout HomeState) -> Void) -> HomeState { var s = calm; f(&s); return s }
        XCTAssertEqual(["listening"], HomeEvents.changes(nil, calm))
        XCTAssertEqual([], HomeEvents.changes(calm, change { $0.battery = 79 }))
        let loud = change { $0.noise = true; $0.motion = true }
        XCTAssertEqual(["noise", "motion"], HomeEvents.changes(calm, loud))
        XCTAssertEqual(["quiet"], HomeEvents.changes(loud, calm))
        XCTAssertEqual(["not_listening", "problem", "not_charging"], HomeEvents.changes(calm, change { $0.listening = false; $0.problem = "connection"; $0.charging = false }))
        let m = try XCTUnwrap(Http.json(HomeEvents.message("noise", calm, phone: "iPhone")))
        XCTAssertEqual("noise", m.text("event")); XCTAssertEqual("Mia", m.text("baby")); XCTAssertEqual("iPhone", m.text("phone"))
    }

    func testWebhookAddresses() throws {
        for good in ["https://example.org/x", "http://homeassistant.local:8123/api/webhook/abc", "http://192.168.1.4/"] { XCTAssertTrue(Webhook.isUrl(good), good) }
        for bad in ["", "ftp://x/", "http://me:pw@host/", "homeassistant.local", "http://a/ b"] { XCTAssertFalse(Webhook.isUrl(bad), bad) }
        for near in ["10.0.0.1", "172.16.0.1", "192.168.1.4", "169.254.1.1", "127.0.0.1", "::1", "fe80::1", "fd00::1", "fe80::1%en0"] { XCTAssertTrue(isLocalAddress(near), near) }
        for far in ["192.0.2.7", "172.32.0.1", "8.8.8.8", "2001:db8::1", "::", "x"] { XCTAssertFalse(isLocalAddress(far), far) }
        let r = try XCTUnwrap(Webhook.plainRequest("http://[fd00::1]:81/hook?a=b", "{}"))
        XCTAssertEqual("fd00::1", r.host); XCTAssertEqual(81, r.port)
        XCTAssertEqual("POST /hook?a=b HTTP/1.1\r\nHost: [fd00::1]:81\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
            String(decoding: r.bytes, as: UTF8.self))
        XCTAssertEqual(204, Webhook.status(Data("HTTP/1.1 204 No Content\r\nA: b\r\n\r\n".utf8)))
        XCTAssertNil(Webhook.status(Data("SSH-2.0\r\n".utf8))); XCTAssertNil(Webhook.status(Data()))
    }

    func testCodeOfABrowser() throws {
        var invite = Invite.create(name: "TV", server: "wss://example.org", relayKey: nil, lan: [], nowSeconds: 0)
        invite.pk = "x"
        let code = invite.encode(prefix: Invite.watch)
        XCTAssertEqual(invite, Invite.decode(code, prefix: Invite.watch))
        XCTAssertNil(Invite.decode(code), "never taken for the code of a baby phone")
        XCTAssertNil(Invite.decode(invite.encode(), prefix: Invite.watch))
    }

    #if canImport(Network)
    /** What a server thread writes and the test waits for. */
    private final class Inbox {
        private let lock = NSCondition()
        private var items: [String] = []
        func add(_ s: String) { lock.lock(); items.append(s); lock.signal(); lock.unlock() }
        func next() -> String? {
            lock.lock(); defer { lock.unlock() }
            let end = Date().addingTimeInterval(10)
            while items.isEmpty { if !lock.wait(until: end) { return nil } }
            return items.removeFirst()
        }
        var all: [String] { lock.lock(); defer { lock.unlock() }; return items }
    }

    /** Listens on this computer and hands every connection on. */
    private final class Server {
        let queue = DispatchQueue(label: "server")
        let listener: NWListener
        private(set) var port = 0
        var connection: NWConnection?

        init(_ onData: @escaping (NWConnection, Data) -> Void) throws {
            listener = try NWListener(using: .tcp)
            let ready = DispatchSemaphore(value: 0)
            listener.stateUpdateHandler = { if case .ready = $0 { ready.signal() } }
            listener.newConnectionHandler = { [weak self] c in
                self?.connection = c
                func receive() {
                    c.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, complete, error in
                        if let d = data { onData(c, d) }
                        if !complete && error == nil { receive() }
                    }
                }
                c.start(queue: self?.queue ?? .main)
                receive()
            }
            listener.start(queue: queue)
            XCTAssertEqual(.success, ready.wait(timeout: .now() + 10))
            port = Int(listener.port?.rawValue ?? 0)
        }

        func drop() { queue.sync { connection?.forceCancel() } }
        func answer(_ c: NWConnection, _ d: Data) { c.send(content: d, completion: .idempotent) }
    }

    /** Understands just enough to check every byte of the client. */
    private func fakeBroker(code: UInt8 = 0) throws -> (Server, Inbox) {
        let seen = Inbox()
        var buffer = Data()
        let server = try Server { c, data in
            buffer.append(data)
            while true {
                let b = [UInt8](buffer)
                var size = 0, shift = 0, at = 1
                var whole = false
                while at < b.count {
                    size |= Int(b[at] & 127) << shift
                    shift += 7; at += 1
                    if b[at - 1] < 128 { whole = true; break }
                }
                if !whole || b.count < at + size { return }
                let end = at + size
                func text() -> String { let n = Int(b[at]) << 8 | Int(b[at + 1]); defer { at += 2 + n }; return String(decoding: b[(at + 2)..<(at + 2 + n)], as: UTF8.self) }
                switch b[0] {
                case 0x10:
                    let name = text(), version = b[at], flags = b[at + 1]
                    at += 4
                    var rest: [String] = []
                    while at < end { rest.append(text()) }
                    seen.add("connect \(name) \(version) \(String(flags, radix: 16)) " + rest.joined(separator: " "))
                    c.send(content: Data([0x20, 2, 0, code]), completion: .idempotent)
                case 0x31:
                    let topic = text()
                    seen.add("publish \(topic) " + String(decoding: b[at..<end], as: UTF8.self))
                case 0xC0:
                    seen.add("ping")
                    c.send(content: Data([0xD0, 0]), completion: .idempotent)
                case 0xE0: seen.add("bye")
                default: seen.add("unknown \(b[0])")
                }
                buffer = Data(b[end...])
            }
        }
        return (server, seen)
    }

    private func nextButPing(_ seen: Inbox) -> String? {
        while let s = seen.next() { if s != "ping" { return s } }
        return nil
    }

    func testMqttTellsTheLatestState() throws {
        let (server, seen) = try fakeBroker()
        let states = Inbox()
        let queue = DispatchQueue(label: "mqtt")
        let mqtt = Mqtt(Broker(host: "127.0.0.1", port: server.port, tls: false), user: "me", password: "secret", clientId: "id", aliveTopic: "alive", queue: queue,
            pingMs: 300, retryMs: 10) { states.add("\($0)") }
        XCTAssertEqual("connect MQTT 4 e6 id alive offline me secret", seen.next())
        XCTAssertEqual("publish alive online", nextButPing(seen))
        let long = String(repeating: "ä", count: 3000)
        queue.async { mqtt.publish("a", "1"); mqtt.publish("a", "1"); mqtt.publish("b", long) }
        XCTAssertEqual("publish a 1", nextButPing(seen)); XCTAssertEqual("publish b " + long, nextButPing(seen), "nothing twice")
        XCTAssertEqual("ping", seen.next()); XCTAssertEqual("ping", seen.next())

        server.drop()
        XCTAssertEqual("connect MQTT 4 e6 id alive offline me secret", nextButPing(seen))
        XCTAssertEqual(["publish alive online", "publish a 1", "publish b " + long], (0..<3).map { _ in nextButPing(seen) }, "everything again")
        queue.async { mqtt.close() }
        XCTAssertEqual("publish alive offline", nextButPing(seen)); XCTAssertEqual("bye", nextButPing(seen))
        XCTAssertEqual(["connecting", "connected", "unreachable", "connecting", "connected"], states.all)
        server.listener.cancel()
    }

    func testMqttWrongPassword() throws {
        let (server, seen) = try fakeBroker(code: 5)
        let states = Inbox()
        let queue = DispatchQueue(label: "mqtt")
        let mqtt = Mqtt(Broker(host: "127.0.0.1", port: server.port, tls: false), user: "", password: "", clientId: "id", aliveTopic: "alive", queue: queue, retryMs: 60_000) { states.add("\($0)") }
        XCTAssertEqual("connect MQTT 4 26 id alive offline", seen.next())
        XCTAssertEqual("connecting", states.next()); XCTAssertEqual("refused", states.next())
        queue.sync { mqtt.close() }
        server.listener.cancel()
    }

    func testMqttNobodyThere() {
        let states = Inbox()
        let queue = DispatchQueue(label: "mqtt")
        let mqtt = Mqtt(Broker(host: "127.0.0.1", port: 1, tls: false), user: "", password: "", clientId: "id", aliveTopic: "alive", queue: queue, retryMs: 60_000) { states.add("\($0)") }
        XCTAssertEqual("connecting", states.next()); XCTAssertEqual("unreachable", states.next())
        queue.sync { mqtt.close() }
    }

    func testWebhookInTheOwnNetwork() async throws {
        let got = Inbox()
        let server = try Server { c, data in
            got.add(String(decoding: data, as: UTF8.self))
            c.send(content: Data("HTTP/1.1 204 No Content\r\n\r\n".utf8), completion: .idempotent)
        }
        let status = await Webhook.send("http://127.0.0.1:\(server.port)/hook?a=b", #"{"event":"test"}"#)
        XCTAssertEqual(204, status)
        XCTAssertTrue(got.all.first?.hasPrefix("POST /hook?a=b HTTP/1.1\r\nHost: 127.0.0.1:\(server.port)\r\n") == true)
        server.listener.cancel()
    }
    #endif
}
