import Foundation

/** Where a baby phone may be in the local network. */
enum LanAddress: Hashable {
    case host(HostPort)
    /** Found by DNS-SD. */
    case service(name: String, type: String, domain: String)
}

protocol LanClientLike: AnyObject {
    var address: LanAddress { get }
    /** The literal address that the connection really uses, once it is known. */
    var resolved: HostPort? { get }
    func start()
    /** `answer`: the other phone will certainly answer. */
    func send(_ data: String, answer: Bool)
    func close()
    /** For how long messages have not been answered. A dead connection can look alive for minutes. */
    func unansweredMs() -> Int64
}

protocol LanServerLike: AnyObject {
    var port: Int { get }
    /** `late`: worthless if it arrives late, so it does not join a queue. */
    func send(topic: String, data: String, late: Bool)
    func disconnect(topic: String)
    func close()
}

/** How the local network is reached. Everything is called on the queue of the `Signaling`, and calls back there. */
struct LanTransport {
    /** `accept` returns false for messages that do not decrypt. Nil: no port could be opened. */
    var server: (_ queue: DispatchQueue, _ preferredPort: Int, _ knowsTopic: @escaping (String) -> Bool, _ accept: @escaping (_ topic: String, _ data: String) -> Bool,
                 _ onJoined: @escaping (String) -> Void) -> LanServerLike?
    var client: (_ queue: DispatchQueue, _ address: LanAddress, _ topic: String, _ onConnected: @escaping (LanClientLike) -> Void,
                 _ onMessage: @escaping (LanClientLike, String) -> Void, _ onClosed: @escaping (LanClientLike) -> Void) -> LanClientLike

    /** Without a local network. */
    static let none = LanTransport(server: { _, _, _, _, _ in nil }, client: { _, address, _, _, _, onClosed in DeadLanClient(address, onClosed) })
}

private final class DeadLanClient: LanClientLike {
    let address: LanAddress
    let resolved: HostPort? = nil
    private let onClosed: (LanClientLike) -> Void
    init(_ address: LanAddress, _ onClosed: @escaping (LanClientLike) -> Void) { self.address = address; self.onClosed = onClosed }
    func start() { onClosed(self) }
    func send(_ data: String, answer: Bool) {}
    func close() {}
    func unansweredMs() -> Int64 { 0 }
}

protocol SignalingListener: AnyObject {
    func onSignal(id: String, signal: Signal)
    /** The other phone may be there now. */
    func onReachable(id: String)
    func onStateChanged()
    /** `id`: the pair that it is about, if the server says so. */
    func onServerError(url: String, code: String, id: String?)
    /** `others` take over if `url` fails. To be stored and passed to the constructor next time. */
    func onOtherServers(url: String, others: [String])
}

/**
 * Sends and receives encrypted signals of several pairs over every way that works: LAN and servers.
 * Belongs to one role: a baby phone listens on the LAN, a parent phone connects.
 * All methods must be called on `queue`, and all callbacks run there.
 */
final class Signaling: ServerClientListener {
    private static let silentMs: Int64 = 6_000
    private static let maxServers = 3

    private final class Peer {
        let id: String
        let keys: PairKeys
        let server: String
        var relayKey: String?
        var lan: Set<HostPort>
        let filter = SignalFilter()
        var clients: [LanAddress: LanClientLike] = [:]
        var online = false
        var urgent = false

        init(id: String, keys: PairKeys, server: String, relayKey: String?, lan: Set<HostPort>) {
            self.id = id; self.keys = keys; self.server = server; self.relayKey = relayKey; self.lan = lan
        }
    }

    /** `video`: see `Frame.video`. */
    private struct Ice {
        var servers: [IceServer]
        var relay: Bool
        var video: Int?
    }

    private struct ServerId: Hashable {
        let url: String
        let relayKey: String?
    }

    private let queue: DispatchQueue
    private let role: Role
    private weak var listener: SignalingListener?
    private let transport: LanTransport
    private var peers: [Peer] = []
    private var servers: [ServerId: ServerClient] = [:]
    private var ice: [ObjectIdentifier: Ice] = [:]
    private var others: [String: [String]]
    private var lanServer: LanServerLike?
    private var discovered: Set<LanAddress> = []

    /** `known`: what servers have said earlier about others, so that these also help if the first one is down at the start. */
    init(queue: DispatchQueue, role: Role, listener: SignalingListener, transport: LanTransport, known: [String: [String]] = [:]) {
        self.queue = queue
        self.role = role
        self.listener = listener
        self.transport = transport
        others = known
    }

    private func peer(_ id: String) -> Peer? { peers.first { $0.id == id } }

    var lanPort: Int? { lanServer?.port }

    /** Nil if no port can be opened. */
    @discardableResult
    func listen(preferredPort: Int) -> Int? {
        if let s = lanServer { return s.port }
        let server = transport.server(queue, preferredPort, { [weak self] topic in self?.peers.contains { $0.keys.lanTopic == topic } ?? false }, { [weak self] topic, data in
            guard let self = self, let peer = self.peers.first(where: { $0.keys.lanTopic == topic }),
                  let signal = peer.keys.open(data, sender: self.role.other, topic: topic) else { return false }
            self.deliver(peer.id, signal)
            return true
        }, { [weak self] topic in
            guard let self = self, let peer = self.peers.first(where: { $0.keys.lanTopic == topic }) else { return }
            self.listener?.onReachable(id: peer.id)
        })
        lanServer = server
        return server?.port
    }

    func add(id: String, keys: PairKeys, server: String, relayKey: String?, lan: [HostPort] = []) {
        remove(id)
        let peer = Peer(id: id, keys: keys, server: server, relayKey: relayKey, lan: Set(lan))
        peers.append(peer)
        joinServer(peer)
        connectLan()
    }

    /** Asks the server for a relay with another key. Connections in the local network stay. */
    func setRelayKey(_ id: String, _ relayKey: String?) {
        guard let peer = peer(id), peer.relayKey != relayKey else { return }
        leaveServer(peer)
        peer.relayKey = relayKey
        joinServer(peer)
    }

    /** The server knows one phone per role and pair. While two parent phones use the same pairing code, they take turns. */
    func joinAgain(_ id: String) {
        guard let peer = peer(id) else { return }
        clients(peer).filter { $0.connected }.forEach { $0.join(peer.keys.serverTopic, role) }
    }

    /** Both phones use all of them at the same time. So they find each other as long as one works, and nobody has to notice a failure. */
    private func urls(_ peer: Peer) -> [String] {
        if peer.server.isEmpty { return [] }
        var result = [peer.server]
        for u in others[peer.server] ?? [] where !result.contains(u) { result.append(u) }
        return result
    }

    private func joinServer(_ peer: Peer) {
        for url in urls(peer) {
            let key = ServerId(url: url, relayKey: peer.relayKey)
            let client: ServerClient
            if let c = servers[key] { client = c } else {
                client = ServerClient(queue: queue, url: url, relayKey: peer.relayKey, listener: self)
                servers[key] = client
                client.start()
            }
            updateUrgent(client)
            client.join(peer.keys.serverTopic, role)
        }
    }

    /** The other phone is missing: find out quickly whether the servers still answer. */
    func setUrgent(_ id: String, _ on: Bool) {
        guard let peer = peer(id), peer.urgent != on else { return }
        peer.urgent = on
        clients(peer).forEach(updateUrgent)
    }

    private func updateUrgent(_ client: ServerClient) {
        client.urgent = peers.contains { p in p.urgent && clients(p).contains { $0 === client } }
    }

    /** A server has answered just now, so this phone is online. */
    func serverAnswers(_ id: String) -> Bool { clients(id).contains { $0.heardWithin(Fault.recentMs) } }

    func onOtherServers(_ client: ServerClient, urls: [String]) {
        // Only the server that the user has chosen may name others: they get the relay key, too.
        let users = peers.filter { $0.server == client.url }
        if users.isEmpty { return }
        var new: [String] = []
        for u in urls where !u.isEmpty && u != client.url && isServerUrl(u) && !new.contains(u) { new.append(u) }
        new = Array(new.prefix(Signaling.maxServers - 1))
        let old = others[client.url] ?? []
        if new == old { return }
        others[client.url] = new
        for p in users { for gone in old where !new.contains(gone) { leaveServer(p, gone) } }
        users.forEach(joinServer)
        listener?.onOtherServers(url: client.url, others: new)
    }

    func remove(_ id: String) {
        guard let peer = peer(id) else { return }
        peers.removeAll { $0 === peer }
        self.clients(peer).forEach(updateUrgent)
        lanServer?.disconnect(topic: peer.keys.lanTopic)
        let clients = Array(peer.clients.values)
        peer.clients.removeAll()
        clients.forEach { $0.close() }
        leaveServer(peer)
    }

    private func leaveServer(_ peer: Peer) { urls(peer).forEach { leaveServer(peer, $0) } }

    private func leaveServer(_ peer: Peer, _ url: String) {
        let key = ServerId(url: url, relayKey: peer.relayKey)
        guard let client = servers[key] else { return }
        client.leave(peer.keys.serverTopic)
        if !peers.contains(where: { $0 !== peer && urls($0).contains(url) && $0.relayKey == peer.relayKey }) {
            servers[key] = nil
            ice[ObjectIdentifier(client)] = nil
            client.stop()
        }
    }

    func close() {
        peers.map { $0.id }.forEach(remove)
        lanServer?.close()
        lanServer = nil
    }

    /** Baby phones found by DNS-SD. It is unknown which phone they belong to. */
    func setDiscovered(_ addresses: Set<LanAddress>) {
        discovered = addresses
        connectLan()
    }

    /**
     * Parent only: tries every known address that has no connection. Call it every few seconds.
     * `replaceSilent`: also opens those connections again that do not answer.
     */
    func connectLan(replaceSilent: Bool = false) {
        if role != .parent { return }
        if replaceSilent {
            for peer in peers {
                for c in peer.clients.values where c.unansweredMs() > Signaling.silentMs {
                    if peer.clients[c.address] === c { peer.clients[c.address] = nil }
                    c.close()
                }
            }
        }
        for peer in peers {
            for address in discovered.union(peer.lan.map { LanAddress.host($0) }) {
                if peer.clients[address] != nil || peer.clients.count >= 8 { continue }
                let client = transport.client(queue, address, peer.keys.lanTopic, { [weak self, weak peer] _ in
                    guard let self = self, let peer = peer, self.peers.contains(where: { $0 === peer }) else { return }
                    self.listener?.onReachable(id: peer.id)
                }, { [weak self, weak peer] c, data in
                    guard let self = self, let peer = peer else { return }
                    guard let signal = peer.keys.open(data, sender: self.role.other, topic: peer.keys.lanTopic) else { return c.close() }
                    if let r = c.resolved { peer.lan.insert(r) } // works, so remember it
                    self.deliver(peer.id, signal)
                }, { [weak peer] c in
                    if let peer = peer, peer.clients[c.address] === c { peer.clients[c.address] = nil }
                })
                peer.clients[address] = client
                client.start()
            }
        }
    }

    /** Addresses that worked, to be stored and passed to `add` next time. */
    func lanAddresses(_ id: String) -> Set<HostPort> { peer(id)?.lan ?? [] }

    func onNetworkChange() {
        servers.values.forEach { $0.reconnect() }
        for p in peers {
            let clients = Array(p.clients.values)
            p.clients.removeAll()
            clients.forEach { $0.close() }
        }
        connectLan()
    }

    func send(_ id: String, _ signal: Signal) {
        guard let peer = peer(id) else { return }
        let connected = clients(peer).filter { $0.connected }
        if !connected.isEmpty {
            let data = peer.keys.seal(signal, sender: role, topic: peer.keys.serverTopic)
            connected.forEach { $0.send(topic: peer.keys.serverTopic, data: data, late: signal.k != Signal.sound) }
        }
        let lan = peer.keys.lanTopic
        if role == .baby { lanServer?.send(topic: lan, data: peer.keys.seal(signal, sender: role, topic: lan), late: signal.k != Signal.sound) }
        else if !peer.clients.isEmpty {
            let data = peer.keys.seal(signal, sender: role, topic: lan)
            // An older baby phone does not know this question, and its silence does not mean that the connection is dead.
            peer.clients.values.forEach { $0.send(data, answer: signal.k != Signal.ask) }
        }
    }

    private func clients(_ peer: Peer) -> [ServerClient] { urls(peer).compactMap { servers[ServerId(url: $0, relayKey: peer.relayKey)] } }
    private func clients(_ id: String) -> [ServerClient] { peer(id).map(clients) ?? [] }
    private func ice(_ id: String) -> [Ice] { clients(id).compactMap { ice[ObjectIdentifier($0)] } }

    /** Of all servers, so that a connection can also change to another relay. */
    func iceServers(_ id: String) -> [IceServer] {
        var result: [IceServer] = []
        for s in ice(id).flatMap({ $0.servers }) where !result.contains(s) { result.append(s) }
        return result
    }
    /** Nil until a server has answered. */
    func relayOffered(_ id: String) -> Bool? {
        let all = ice(id).map { $0.relay }
        return all.isEmpty ? nil : all.contains(true)
    }
    func hasRelay(_ id: String) -> Bool { relayOffered(id) == true }
    /** The relay is not just open for everybody. */
    func keyAccepted(_ id: String) -> Bool { ice(id).contains { $0.relay && $0.video == nil } }
    /** There is a relay for everybody, but it has nothing left at the moment. */
    func relayPaused(_ id: String) -> Bool { !hasRelay(id) && ice(id).contains { $0.video != nil } }
    /** What the relay at `relayUrl` lets through for the picture, see `Frame.video`. If it is not known which one: the least of all. */
    func videoLimit(_ id: String, relayUrl: String?) -> Int? {
        let relays = ice(id).filter { $0.relay }
        let named = relays.filter { i in i.servers.contains { s in relayUrl != nil && s.urls.contains(relayUrl!) } }
        return (named.isEmpty ? relays : named).compactMap { $0.video }.min()
    }
    func serverConnected(_ id: String) -> Bool { clients(id).contains { $0.connected } }

    private func deliver(_ id: String, _ signal: Signal) {
        guard let peer = peer(id) else { return }
        // The emergency path counts by itself, and would push everything else out of this memory.
        if signal.k == Signal.ask || signal.k == Signal.sound || peer.filter.isNew(signal) { listener?.onSignal(id: id, signal: signal) }
    }

    private func byServerTopic(_ client: ServerClient, _ topic: String) -> Peer? {
        peers.first { p in p.keys.serverTopic == topic && clients(p).contains { $0 === client } }
    }

    func onServerState(_ client: ServerClient, connected: Bool) { listener?.onStateChanged() }

    func onPeer(_ client: ServerClient, topic: String, online: Bool) {
        guard let peer = byServerTopic(client, topic) else { return }
        peer.online = online
        if online { listener?.onReachable(id: peer.id) }
    }

    func onMessage(_ client: ServerClient, topic: String, data: String) {
        guard let peer = byServerTopic(client, topic), let signal = peer.keys.open(data, sender: role.other, topic: topic) else { return }
        deliver(peer.id, signal)
    }

    func onIceServers(_ client: ServerClient, servers: [IceServer], relay: Bool, video: Int?) {
        ice[ObjectIdentifier(client)] = Ice(servers: servers, relay: relay, video: video)
        listener?.onStateChanged()
    }

    func onVideoLimit(_ client: ServerClient, video: Int) {
        guard ice[ObjectIdentifier(client)] != nil else { return }
        ice[ObjectIdentifier(client)]?.video = video
        listener?.onStateChanged()
    }

    func onServerError(_ client: ServerClient, code: String, topic: String?) {
        listener?.onServerError(url: client.url, code: code, id: topic.flatMap { byServerTopic(client, $0)?.id })
    }
}
