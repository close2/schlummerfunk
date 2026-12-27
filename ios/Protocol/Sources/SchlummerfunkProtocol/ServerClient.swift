import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

protocol ServerClientListener: AnyObject {
    func onServerState(_ client: ServerClient, connected: Bool)
    func onPeer(_ client: ServerClient, topic: String, online: Bool)
    func onMessage(_ client: ServerClient, topic: String, data: String)
    /** `video`: see `Frame.video`. */
    func onIceServers(_ client: ServerClient, servers: [IceServer], relay: Bool, video: Int?)
    /** The relay for everybody has another limit now. */
    func onVideoLimit(_ client: ServerClient, video: Int)
    func onServerError(_ client: ServerClient, code: String, topic: String?)
    /** The operator has more servers, which can take over. */
    func onOtherServers(_ client: ServerClient, urls: [String])
}

/**
 * Keeps one connection to the server open for as long as it runs, whatever happens.
 * All methods must be called on `queue`, and all callbacks run there.
 */
final class ServerClient {
    static let pingPause: Int64 = 25_000
    static let silenceLimit: Int64 = 40_000
    /** With at least two unanswered pings before the end. */
    static let urgentPing: Int64 = 5_000
    static let urgentSilence: Int64 = 15_000
    static let firstPause: Int64 = 2_000
    static let longestPause: Int64 = 15_000
    /** Messages that the system has not sent yet. */
    private static let maxPending = 5
    static let iceRefresh: Int64 = 6 * 3600_000
    static let iceRetry: Int64 = 10 * 60_000
    static let connectLimit: Int64 = 15_000
    private static let http = URLSession(configuration: .ephemeral)

    let url: String
    private let relayKey: String?
    private let queue: DispatchQueue
    private weak var listener: ServerClientListener?

    private var topics: [(topic: String, role: Role)] = []
    private var socket: URLSessionWebSocketTask?
    private var running = false
    private var timer: DispatchSourceTimer?
    private var retry: DispatchWorkItem?
    private var pause = ServerClient.firstPause
    private(set) var connected = false
    /** Somebody waits for the other phone. Then a dead connection must be noticed sooner, and it must be clear whether the server answers. */
    var urgent = false { didSet { if urgent && !oldValue { urgentSince = now() } } }
    private var urgentSince: Int64 = 0
    private var pending = 0

    // Of the current connection.
    private var reached = false
    private var startedAt: Int64 = 0
    private var lastPing: Int64 = 0
    private var nextIce: Int64 = 0
    private var relay: Bool?
    private var lastHeard: Int64 = 0

    init(queue: DispatchQueue, url: String, relayKey: String?, listener: ServerClientListener) {
        self.queue = queue
        self.url = url
        self.relayKey = relayKey
        self.listener = listener
    }

    func start() {
        if running { return }
        running = true
        connect()
    }

    func stop() {
        running = false
        retry?.cancel()
        retry = nil
        close()
    }

    func join(_ topic: String, _ role: Role) {
        topics.removeAll { $0.topic == topic }
        topics.append((topic, role))
        send(Frame(t: "join", topic: topic, role: role.wire))
    }

    func leave(_ topic: String) {
        topics.removeAll { $0.topic == topic }
        send(Frame(t: "leave", topic: topic))
    }

    /** The server has answered within this time. */
    func heardWithin(_ ms: Int64) -> Bool { connected && now() - lastHeard <= ms }

    /** `late`: worthless if it arrives late, so it does not join a queue. */
    func send(topic: String, data: String, late: Bool = true) {
        if !late && pending > ServerClient.maxPending { return }
        send(Frame(t: "msg", topic: topic, data: data))
    }

    /** Somewhere between half and all of it: after a restart of the server not all phones must come back in the same moment. */
    static func spread(_ pause: Int64) -> Int64 { Int64.random(in: pause / 2...pause) }

    /** After a network change the old connection is dead, but nobody tells. */
    func reconnect() {
        if !running { return }
        retry?.cancel()
        retry = nil
        close()
        connect()
    }

    private func send(_ frame: Frame) {
        guard connected, let s = socket else { return }
        pending += 1
        s.send(.string(frame.encode())) { [weak self] _ in
            self?.queue.async { if let c = self, c.socket === s { c.pending -= 1 } }
        }
    }

    private func now() -> Int64 { monotonicMs() + 1 }

    /** Ends the connection, if there is one. */
    private func close() {
        timer?.cancel()
        timer = nil
        socket?.cancel(with: .goingAway, reason: nil)
        socket = nil
        if connected {
            connected = false
            listener?.onServerState(self, connected: false)
        }
    }

    private func ended(_ s: URLSessionWebSocketTask) {
        guard socket === s else { return }
        close()
        guard running else { return }
        if reached { pause = ServerClient.firstPause }
        let item = DispatchWorkItem { [weak self] in self?.connect() }
        retry = item
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(ServerClient.spread(pause))), execute: item)
        pause = min(pause * 2, ServerClient.longestPause)
    }

    private func connect() {
        guard running, socket == nil else { return }
        var base = url
        while base.hasSuffix("/") { base.removeLast() }
        guard isServerUrl(url), !url.isEmpty, let address = URL(string: base + "/v1/ws") else {
            let item = DispatchWorkItem { [weak self] in self?.connect() }
            retry = item
            queue.asyncAfter(deadline: .now() + 15, execute: item)
            return
        }
        let s = ServerClient.http.webSocketTask(with: address)
        socket = s
        pending = 0
        reached = false
        startedAt = now()
        lastPing = 0
        nextIce = 0
        relay = nil
        lastHeard = startedAt
        s.resume()
        receive(s)
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 1, repeating: 1)
        t.setEventHandler { [weak self] in self?.tick(s) }
        timer = t
        t.resume()
    }

    private func receive(_ s: URLSessionWebSocketTask) {
        s.receive { [weak self] result in
            guard let self = self else { return }
            self.queue.async {
                guard self.socket === s else { return }
                switch result {
                case .failure: self.ended(s)
                case .success(let message):
                    if case .string(let text) = message, text.utf8.count <= 256 * 1024, let frame = Frame.decode(text) { self.handle(frame) }
                    if self.socket === s { self.receive(s) }
                }
            }
        }
    }

    private func handle(_ frame: Frame) {
        let time = now()
        lastHeard = time
        if frame.t == "welcome" {
            reached = true
            connected = true
            for (topic, role) in topics { send(Frame(t: "join", topic: topic, role: role.wire)) }
            listener?.onServerState(self, connected: true)
            listener?.onOtherServers(self, urls: frame.others ?? [])
            return
        }
        // The relay credentials expire after a day. If the server was busy, ask earlier.
        if frame.t == "ice" { relay = frame.relay }
        if frame.t == "relay" && frame.relay != relay { nextIce = time } // switched on or off
        if frame.t == "ice" { nextIce = time + (relayKey != nil && frame.relay != true ? ServerClient.iceRetry : ServerClient.iceRefresh) }
        switch frame.t {
        case "peer": if let topic = frame.topic { listener?.onPeer(self, topic: topic, online: frame.online == true) }
        case "msg": if let topic = frame.topic, let data = frame.data { listener?.onMessage(self, topic: topic, data: data) }
        case "ice": listener?.onIceServers(self, servers: frame.servers ?? [], relay: frame.relay == true, video: frame.video)
        case "relay": if let video = frame.video { listener?.onVideoLimit(self, video: video) }
        case "error": listener?.onServerError(self, code: frame.code ?? "unknown", topic: frame.topic)
        default: break
        }
    }

    private func tick(_ s: URLSessionWebSocketTask) {
        guard socket === s else { return }
        let time = now()
        let dead = time - lastHeard > ServerClient.silenceLimit || (urgent && connected && time - max(lastHeard, urgentSince) > ServerClient.urgentSilence)
        if dead || (!connected && time - startedAt > ServerClient.connectLimit) { return ended(s) }
        if !connected { return }
        if time - lastPing >= (urgent ? ServerClient.urgentPing : ServerClient.pingPause) {
            lastPing = time
            send(Frame(t: "ping"))
        }
        if time >= nextIce {
            nextIce = time + ServerClient.iceRetry
            send(Frame(t: "ice", relayKey: relayKey))
        }
    }
}
