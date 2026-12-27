import Foundation
import XCTest
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
#if canImport(Network)
import Network
#endif
@testable import SchlummerfunkProtocol

/** With the real server: its binary is named by SF_TEST_SERVER_BINARY. */
final class SignalingTests: XCTestCase {
    private let queue = DispatchQueue(label: "test")
    private let key = PairKeys(Data(repeating: 7, count: 32))
    private var servers: [Process] = []
    private var open: [Phone] = []

    private final class Phone: SignalingListener {
        let role: Role
        let queue: DispatchQueue
        private let lock = NSLock()
        private var _others: [String: [String]] = [:]
        private var _signals: [Signal] = []
        private var _errors: [String] = []
        private var _errorIds: [String?] = []
        private var _reachable = 0
        private(set) var signaling: Signaling!
        private let sequence = SignalSequence()

        init(_ role: Role, queue: DispatchQueue, transport: LanTransport, known: [String: [String]] = [:]) {
            self.role = role
            self.queue = queue
            signaling = Signaling(queue: queue, role: role, listener: self, transport: transport, known: known)
        }

        private func locked<T>(_ block: () -> T) -> T { lock.lock(); defer { lock.unlock() }; return block() }
        var others: [String: [String]] { locked { _others } }
        var signals: [Signal] { locked { _signals } }
        var errors: [String] { locked { _errors } }
        var errorIds: [String?] { locked { _errorIds } }
        var reachable: Int { locked { _reachable } }

        func onSignal(id: String, signal: Signal) { locked { _signals.append(signal) } }
        func onReachable(id: String) { locked { _reachable += 1 } }
        func onStateChanged() {}
        func onOtherServers(url: String, others: [String]) { locked { _others[url] = others } }
        func onServerError(url: String, code: String, id: String?) { locked { _errors.append(code); _errorIds.append(id) } }
        func send(_ k: String) { queue.sync { signaling.send("p", sequence.number(Signal(k: k, v: 1, min: 1, sid: role.wire))) } }
    }

    private var transport: LanTransport {
        #if canImport(Network)
        return .network(announce: false)
        #else
        return .none
        #endif
    }

    private func phone(_ role: Role, known: [String: [String]] = [:]) -> Phone {
        let p = Phone(role, queue: queue, transport: transport, known: known)
        open.append(p)
        return p
    }

    private func onThread<T>(_ block: () -> T) -> T { queue.sync(execute: block) }

    private func eventually(_ what: String, ms: Int = 8000, file: StaticString = #filePath, line: UInt = #line, _ check: () -> Bool) {
        let end = Date().addingTimeInterval(Double(ms) / 1000)
        while !check() {
            if Date() > end { return XCTFail("timeout: \(what)", file: file, line: line) }
            Thread.sleep(forTimeInterval: 0.02)
        }
    }

    override func tearDown() {
        onThread { open.forEach { $0.signaling.close() } }
        open = []
        servers.forEach { if $0.isRunning { $0.terminate(); $0.waitUntilExit() } }
        servers = []
    }

    private func freePort() -> Int { Int.random(in: 20_000...60_000) }

    private func get(_ url: String) -> String? {
        final class Box { var text: String? }
        let done = DispatchSemaphore(value: 0)
        let result = Box()
        URLSession.shared.dataTask(with: URL(string: url)!) { data, _, _ in
            result.text = data.map { String(decoding: $0, as: UTF8.self) }
            done.signal()
        }.resume()
        done.wait()
        return result.text
    }

    @discardableResult
    private func startServer(_ port: Int, _ env: [String: String] = [:]) throws -> Process {
        guard let binary = ProcessInfo.processInfo.environment["SF_TEST_SERVER_BINARY"], FileManager.default.isExecutableFile(atPath: binary) else {
            throw XCTSkip("SF_TEST_SERVER_BINARY is not set")
        }
        let p = Process()
        p.executableURL = URL(fileURLWithPath: binary)
        p.environment = ProcessInfo.processInfo.environment.merging(["SF_LISTEN": "127.0.0.1:\(port)", "SF_STUN_LISTEN": "127.0.0.1:\(freePort())"]) { $1 }.merging(env) { $1 }
        p.standardOutput = FileHandle.nullDevice
        p.standardError = FileHandle.nullDevice
        try p.run()
        servers.append(p)
        eventually("server starts") { get("http://127.0.0.1:\(port)/healthz") == "ok\n" }
        return p
    }

    private func stop(_ p: Process) {
        p.terminate()
        p.waitUntilExit()
    }

    func testThroughTheServer() throws {
        let port = freePort()
        let first = try startServer(port, ["SF_RELAY_KEYS": "0123456789abcdef", "SF_RELAY_PUBLIC_IP": "203.0.113.5"])
        let url = "ws://127.0.0.1:\(port)"
        let baby = phone(.baby), parent = phone(.parent)
        onThread { baby.signaling.add(id: "p", keys: key, server: url, relayKey: "0123456789abcdef"); parent.signaling.add(id: "p", keys: key, server: url, relayKey: "wrong") }
        eventually("both online") { baby.reachable > 0 && parent.reachable > 0 }
        parent.send("hello"); eventually("hello") { baby.signals.contains { $0.k == "hello" } }
        baby.send("offer"); eventually("offer") { parent.signals.contains { $0.k == "offer" } }
        eventually("ice servers") { onThread { baby.signaling.iceServers("p").count == 2 && parent.signaling.iceServers("p").count == 1 } }
        XCTAssertTrue(onThread { baby.signaling.hasRelay("p") }); XCTAssertFalse(onThread { parent.signaling.hasRelay("p") })
        XCTAssertTrue(parent.errors.contains("bad-relay-key"))
        XCTAssertTrue(onThread { baby.signaling.keyAccepted("p") })

        // Another device takes the baby phone's place: it hears about it, and for which pair.
        let thief = phone(.baby)
        onThread { thief.signaling.add(id: "p", keys: key, server: url, relayKey: nil) }
        eventually("replaced") { baby.errors.contains("replaced") && baby.errorIds.contains("p") }
        let seen = (baby.reachable, parent.reachable)
        onThread { thief.signaling.remove("p"); baby.signaling.joinAgain("p") }
        eventually("back again") { baby.reachable > seen.0 && parent.reachable > seen.1 }

        // The server restarts: both come back without help.
        let before = parent.reachable
        stop(first)
        try startServer(port)
        eventually("reconnect", ms: 20_000) { parent.reachable > before }
        parent.send("again"); eventually("again") { baby.signals.contains { $0.k == "again" } }
    }

    /** The first server names a second one. Either may fail, also before the phones are started again. */
    func testAnotherServerTakesOver() throws {
        let a = freePort(), b = freePort()
        let urlA = "ws://127.0.0.1:\(a)", urlB = "ws://127.0.0.1:\(b)"
        let relay = ["SF_RELAY_KEYS": "a-relay-key-for-tests", "SF_RELAY_PUBLIC_IP": "203.0.113.5"]
        let first = try startServer(a, relay.merging(["SF_OTHER_SERVERS": urlB]) { $1 })
        let second = try startServer(b, relay)
        let baby = phone(.baby), parent = phone(.parent)
        for p in [baby, parent] { onThread { p.signaling.add(id: "p", keys: key, server: urlA, relayKey: "a-relay-key-for-tests") } }
        eventually("both know the second one") { [baby, parent].allSatisfy { $0.others[urlA] == [urlB] } }
        func relays(_ p: Phone) -> Int { onThread { p.signaling.iceServers("p").filter { $0.credential != nil }.count } }
        eventually("relays of both servers") { relays(baby) == 2 && relays(parent) == 2 }
        parent.send("one")
        eventually("arrives") { baby.signals.contains { $0.k == "one" } }
        Thread.sleep(forTimeInterval: 0.3)
        XCTAssertEqual(1, baby.signals.filter { $0.k == "one" }.count, "only once")

        stop(first)
        parent.send("two")
        eventually("the second one works at once", ms: 1000) { baby.signals.contains { $0.k == "two" } }
        XCTAssertTrue(onThread { parent.signaling.serverConnected("p") && parent.signaling.hasRelay("p") })

        let late = phone(.parent, known: parent.others)
        onThread { parent.signaling.close(); late.signaling.add(id: "p", keys: key, server: urlA, relayKey: nil) }
        eventually("a new start without the first one") { late.reachable > 0 }

        try startServer(a, relay)
        eventually("the operator has removed the second one", ms: 20_000) { late.others[urlA] == [] && baby.others[urlA] == [] }
        stop(second)
        eventually("everything goes over the first one again", ms: 20_000) {
            let connected = onThread { late.signaling.serverConnected("p") }
            late.send("three")
            return connected && baby.signals.contains { $0.k == "three" }
        }
    }

    func testRelayKeyEnteredLater() throws {
        let port = freePort()
        try startServer(port, ["SF_RELAY_KEYS": "a-relay-key-for-tests", "SF_RELAY_PUBLIC_IP": "203.0.113.5"])
        let url = "ws://127.0.0.1:\(port)"
        let baby = phone(.baby), parent = phone(.parent)
        onThread {
            baby.signaling.add(id: "p", keys: key, server: url, relayKey: nil)
            baby.signaling.add(id: "q", keys: PairKeys(Data(count: 32)), server: url, relayKey: nil)
            parent.signaling.add(id: "p", keys: key, server: url, relayKey: nil)
        }
        eventually("no relay") { onThread { baby.signaling.relayOffered("p") == false && parent.signaling.relayOffered("p") == false } }
        onThread { baby.signaling.setRelayKey("p", "this-is-the-wrong-key") }
        eventually("refused") { baby.errors.contains("bad-relay-key") }
        onThread { baby.signaling.setRelayKey("p", "a-relay-key-for-tests"); parent.signaling.setRelayKey("p", "a-relay-key-for-tests") }
        eventually("relay") { onThread { baby.signaling.hasRelay("p") && parent.signaling.hasRelay("p") } }
        XCTAssertFalse(onThread { baby.signaling.hasRelay("q") }, "another pair keeps its own")
        parent.send("hello"); eventually("hello") { baby.signals.contains { $0.k == "hello" } }
        let direct = parent.reachable
        onThread { baby.signaling.setRelayKey("p", nil) }
        eventually("comes back") { parent.reachable > direct && onThread { baby.signaling.relayOffered("p") == false } }
    }

    /** A relay for everybody, on servers that have used nothing, 95 % and all of what they may use in a month. */
    func testRelayForEverybody() throws {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = TimeZone(identifier: "UTC")
        f.dateFormat = "yyyy-MM"
        let month = f.string(from: Date())
        let folder = temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        for (used, limit) in [(0, 1000 as Int?), (950, 0), (1000, nil)] {
            let port = freePort()
            let file = folder.appendingPathComponent("relay-\(used).json")
            try #"{"month":"\#(month)","monthBytes":\#(used)000000000}"#.write(to: file, atomically: true, encoding: .utf8)
            try startServer(port, ["SF_RELAY_OPEN": "true", "SF_RELAY_MONTHLY_GB": "1000", "SF_STATE_FILE": file.path,
                "SF_RELAY_KEYS": "a-relay-key-for-tests", "SF_RELAY_PUBLIC_IP": "203.0.113.5"])
            let p = phone(.baby)
            onThread {
                p.signaling.add(id: "p", keys: key, server: "ws://127.0.0.1:\(port)", relayKey: nil)
                p.signaling.add(id: "owner", keys: PairKeys(Data(count: 32)), server: "ws://127.0.0.1:\(port)", relayKey: "a-relay-key-for-tests")
            }
            eventually("answer") { onThread { p.signaling.relayOffered("p") != nil && p.signaling.relayOffered("owner") != nil } }
            onThread {
                let s = p.signaling!
                XCTAssertEqual(limit != nil, s.hasRelay("p"), "\(used) GB")
                XCTAssertEqual(limit == nil, s.relayPaused("p"), "\(used) GB")
                XCTAssertEqual(limit, s.videoLimit("p", relayUrl: nil), "\(used) GB")
                XCTAssertFalse(s.keyAccepted("p"))
                // The owner has no limits.
                XCTAssertTrue(s.keyAccepted("owner") && !s.relayPaused("owner"), "\(used) GB")
                XCTAssertNil(s.videoLimit("owner", relayUrl: "turn:203.0.113.5:3478?transport=udp"))
            }
        }
    }

    #if canImport(Network)
    private func listen(_ baby: Phone) -> Int {
        onThread { _ = baby.signaling.listen(preferredPort: 0) }
        eventually("port") { onThread { (baby.signaling.lanPort ?? 0) > 0 } }
        return onThread { baby.signaling.lanPort ?? 0 }
    }

    func testLanOnly() {
        let baby = phone(.baby), parent = phone(.parent)
        let port = listen(baby)
        onThread { baby.signaling.add(id: "p", keys: key, server: "", relayKey: nil) }
        onThread { parent.signaling.add(id: "p", keys: key, server: "", relayKey: nil, lan: [HostPort(host: "127.0.0.1", port: port)]) }
        eventually("reachable") { parent.reachable > 0 && baby.reachable > 0 }
        parent.send("hello")
        eventually("hello") { baby.signals.contains { $0.k == "hello" } }
        baby.send("offer")
        eventually("offer") { parent.signals.contains { $0.k == "offer" } }
        XCTAssertEqual([HostPort(host: "127.0.0.1", port: port)], onThread { parent.signaling.lanAddresses("p") })

        // The baby phone restarts the network: the parent connects again.
        onThread { parent.signaling.onNetworkChange() }
        eventually("again") {
            onThread { parent.signaling.connectLan() }
            parent.send("again")
            return baby.signals.contains { $0.k == "again" }
        }
    }

    func testLanAndServerTogetherDeliverOnce() throws {
        let port = freePort()
        try startServer(port)
        let url = "ws://127.0.0.1:\(port)"
        let baby = phone(.baby), parent = phone(.parent)
        let lan = listen(baby)
        onThread { baby.signaling.add(id: "p", keys: key, server: url, relayKey: nil) }
        onThread { parent.signaling.add(id: "p", keys: key, server: url, relayKey: nil, lan: [HostPort(host: "127.0.0.1", port: lan)]) }
        eventually("both ways") { parent.reachable >= 2 }
        for i in 0..<20 { parent.send("m\(i)") }
        eventually("all") { baby.signals.count >= 20 }
        Thread.sleep(forTimeInterval: 0.3)
        XCTAssertEqual((0..<20).map { "m\($0)" }, baby.signals.map { $0.k })
    }

    func testWebAnswersHaveALimit() async throws {
        let listener = try NWListener(using: .tcp, on: .any)
        listener.newConnectionHandler = { c in
            c.start(queue: .global())
            c.receive(minimumIncompleteLength: 1, maximumLength: 4096) { data, _, _, _ in
                let size = String(decoding: data ?? Data(), as: UTF8.self).contains("/big") ? 600 * 1024 : 1000
                let head = "HTTP/1.1 200 OK\r\nContent-Length: \(size)\r\nConnection: close\r\n\r\n"
                c.send(content: Data(head.utf8) + Data(repeating: 97, count: size), completion: .contentProcessed { _ in })
            }
        }
        listener.start(queue: .global())
        defer { listener.cancel() }
        eventually("port") { (listener.port?.rawValue ?? 0) > 0 }
        let url = "http://127.0.0.1:\(listener.port!.rawValue)"
        let small = await Http.request(url + "/small")
        XCTAssertEqual(200, small?.status); XCTAssertEqual(1000, small?.body.count)
        let big = await Http.request(url + "/big")
        XCTAssertNil(big)
    }

    func testStrangersOnTheLanAreThrownOut() {
        let lock = NSLock()
        var got: [String] = []
        let key = self.key
        let lan = onThread {
            LanServer(queue: queue, preferredPort: 0, announce: false, knowsTopic: { $0 == key.lanTopic }, accept: { t, d in
                let ok = key.open(d, sender: .parent, topic: t) != nil
                if ok { lock.lock(); got.append(d); lock.unlock() }
                return ok
            }, onJoined: { _ in }, firstMessageMs: 500)
        }
        eventually("port") { onThread { lan.port > 0 } }
        let port = NWEndpoint.Port(rawValue: UInt16(onThread { lan.port }))!

        /** True if the server has closed the connection within three seconds. */
        func talk(_ lines: [String], slowly: Bool = false) -> Bool {
            let closed = DispatchSemaphore(value: 0)
            let c = NWConnection(host: "127.0.0.1", port: port, using: .tcp)
            let q = DispatchQueue(label: "talk")
            func read() {
                c.receive(minimumIncompleteLength: 1, maximumLength: 4096) { _, _, complete, error in
                    if complete || error != nil { closed.signal() } else { read() }
                }
            }
            c.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    read()
                    let text = lines.map { $0 + "\n" }.joined()
                    if !text.isEmpty { c.send(content: Data(text.utf8), completion: .contentProcessed { _ in }) }
                case .failed: closed.signal()
                default: break
                }
            }
            c.start(queue: q)
            var result = false
            if slowly {
                // One byte now and then must not keep a place forever.
                let end = Date().addingTimeInterval(5)
                while !result && Date() < end {
                    c.send(content: Data("x".utf8), completion: .contentProcessed { _ in })
                    result = closed.wait(timeout: .now() + 0.1) == .success
                }
            } else {
                result = closed.wait(timeout: .now() + 3) == .success
            }
            c.cancel()
            return result
        }
        XCTAssertTrue(talk([#"{"t":"join","topic":"x"}"#]), "wrong topic")
        XCTAssertTrue(talk([Frame(t: "join", topic: key.lanTopic).encode(), Frame(t: "msg", data: "AAAA").encode()]), "no key")
        XCTAssertTrue(talk([]), "says nothing")
        XCTAssertTrue(talk([String(repeating: "x", count: 70_000)]), "only noise")
        XCTAssertTrue(talk([], slowly: true), "slow noise")
        lock.lock(); XCTAssertTrue(got.isEmpty); lock.unlock()
        // Many silent connections must not lock out a paired phone.
        let flood = (0..<30).map { _ in NWConnection(host: "127.0.0.1", port: port, using: .tcp) }
        flood.forEach { $0.start(queue: DispatchQueue(label: "flood")) }
        defer { flood.forEach { $0.cancel() } }
        let good = Frame(t: "msg", data: key.seal(Signal(k: "hello", sid: "a"), sender: .parent, topic: key.lanTopic))
        XCTAssertFalse(talk([Frame(t: "join", topic: key.lanTopic).encode(), good.encode()]), "a paired phone may stay")
        lock.lock(); XCTAssertEqual(1, got.count); lock.unlock()
        onThread { lan.close() }
    }
    #endif
}
