package monster.hexe.schlummerfunk.protocol

import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Sends and receives encrypted signals of several pairs over every way that works: LAN and servers.
 * Belongs to one role: a baby phone listens on the LAN, a parent phone connects.
 * All methods and callbacks run in [scope], which must be single threaded.
 */
class Signaling(
    private val scope: CoroutineScope,
    private val role: Role,
    private val listener: Listener,
    private val openSocket: (InetSocketAddress) -> Socket = { a -> Socket().apply { connect(a, 3000) } },
    /** What servers have said earlier about [others], so that these also help if the first one is down at the start. */
    known: Map<String, List<String>> = emptyMap(),
) : ServerClient.Listener {
    interface Listener {
        fun onSignal(id: String, signal: Signal)
        /** The other phone may be there now. */
        fun onReachable(id: String)
        fun onStateChanged()
        fun onServerError(url: String, code: String, id: String? = null)
        /** [others] take over if [url] fails. To be stored and passed to the constructor next time. */
        fun onOtherServers(url: String, others: List<String>) {}
    }

    private class Peer(val id: String, val keys: PairKeys, val server: String, var relayKey: String?, var lan: Set<InetSocketAddress>) {
        val filter = SignalFilter()
        val clients = HashMap<InetSocketAddress, LanClient>()
        var online = false
        var urgent = false
    }

    private companion object {
        const val SILENT_MS = 6_000L
        const val MAX_SERVERS = 3
    }

    /** [video]: see [Frame.video]. */
    private data class Ice(val servers: List<IceServer>, val relay: Boolean, val video: Int?)

    private data class ServerId(val url: String, val relayKey: String?)

    private val peers = LinkedHashMap<String, Peer>()
    private val servers = HashMap<ServerId, ServerClient>()
    private val ice = HashMap<ServerClient, Ice>()
    private val others = HashMap(known)
    private var lanServer: LanServer? = null
    private var discovered: Set<InetSocketAddress> = emptySet()

    // Read by LAN threads.
    @Volatile private var lanKeys: Map<String, Pair<String, PairKeys>> = emptyMap()

    val lanPort: Int? get() = lanServer?.port

    fun listen(preferredPort: Int): Int {
        lanServer?.let { return it.port }
        val server = LanServer(preferredPort, { it in lanKeys }, accept@{ topic, data ->
            val (id, keys) = lanKeys[topic] ?: return@accept false
            val signal = keys.open(data, role.other, topic) ?: return@accept false
            scope.launch { deliver(id, signal) }
            true
        }, { topic -> scope.launch { lanKeys[topic]?.first?.let(listener::onReachable) } })
        lanServer = server
        return server.port
    }

    fun add(id: String, keys: PairKeys, server: String, relayKey: String?, lan: Collection<InetSocketAddress> = emptyList()) {
        remove(id)
        val peer = Peer(id, keys, server, relayKey, lan.toSet())
        peers[id] = peer
        lanKeys = peers.values.associate { it.keys.lanTopic to (it.id to it.keys) }
        joinServer(peer)
        connectLan()
    }

    /** Asks the server for a relay with another key. Connections in the local network stay. */
    fun setRelayKey(id: String, relayKey: String?) {
        val peer = peers[id] ?: return
        if (peer.relayKey == relayKey) return
        leaveServer(peer)
        peer.relayKey = relayKey
        joinServer(peer)
    }

    /** The server knows one phone per role and pair. While two parent phones use the same pairing code, they take turns. */
    fun joinAgain(id: String) {
        val peer = peers[id] ?: return
        clients(id).filter { it.connected }.forEach { it.join(peer.keys.serverTopic, role) }
    }

    /** Both phones use all of them at the same time. So they find each other as long as one works, and nobody has to notice a failure. */
    private fun urls(peer: Peer): List<String> = if (peer.server.isEmpty()) emptyList() else (listOf(peer.server) + others[peer.server].orEmpty()).distinct()

    private fun joinServer(peer: Peer) = urls(peer).forEach { url ->
        servers.getOrPut(ServerId(url, peer.relayKey)) { ServerClient(scope, url, peer.relayKey, this).also { it.start() } }
            .also(::updateUrgent).join(peer.keys.serverTopic, role)
    }

    /** The other phone is missing: find out quickly whether the servers still answer. */
    fun setUrgent(id: String, on: Boolean) {
        val peer = peers[id] ?: return
        if (peer.urgent == on) return
        peer.urgent = on
        clients(peer).forEach(::updateUrgent)
    }

    private fun updateUrgent(client: ServerClient) {
        client.urgent = peers.values.any { it.urgent && client in clients(it) }
    }

    /** A server has answered just now, so this phone is online. */
    fun serverAnswers(id: String): Boolean = clients(id).any { it.heardWithin(Fault.RECENT_MS) }

    override fun onOtherServers(client: ServerClient, urls: List<String>) {
        // Only the server that the user has chosen may name others: they get the relay key, too.
        val users = peers.values.filter { it.server == client.url }
        if (users.isEmpty()) return
        val new = urls.filter { it.isNotEmpty() && it != client.url && isServerUrl(it) }.distinct().take(MAX_SERVERS - 1)
        val old = others[client.url].orEmpty()
        if (new == old) return
        others[client.url] = new
        users.forEach { p -> (old - new.toSet()).forEach { leaveServer(p, it) } }
        users.forEach(::joinServer)
        listener.onOtherServers(client.url, new)
    }

    fun remove(id: String) {
        val peer = peers.remove(id) ?: return
        clients(peer).forEach(::updateUrgent)
        lanKeys = peers.values.associate { it.keys.lanTopic to (it.id to it.keys) }
        lanServer?.disconnect(peer.keys.lanTopic)
        peer.clients.values.toList().forEach { it.close() }
        leaveServer(peer)
    }

    private fun leaveServer(peer: Peer) = urls(peer).forEach { leaveServer(peer, it) }

    private fun leaveServer(peer: Peer, url: String) {
        val key = ServerId(url, peer.relayKey)
        val client = servers[key] ?: return
        client.leave(peer.keys.serverTopic)
        if (peers.values.none { it !== peer && url in urls(it) && it.relayKey == peer.relayKey }) {
            servers.remove(key)
            ice.remove(client)
            client.stop()
        }
    }

    fun close() {
        peers.keys.toList().forEach(::remove)
        lanServer?.close()
        lanServer = null
    }

    /** Addresses of baby phones found by DNS-SD. It is unknown which phone they belong to. */
    fun setDiscovered(addresses: Set<InetSocketAddress>) {
        discovered = addresses
        connectLan()
    }

    /**
     * Parent only: tries every known address that has no connection. Call it every few seconds.
     * [replaceSilent]: also opens those connections again that do not answer.
     */
    fun connectLan(replaceSilent: Boolean = false) {
        if (role != Role.PARENT) return
        if (replaceSilent) for (peer in peers.values) peer.clients.values.filter { it.unansweredMs() > SILENT_MS }.forEach {
            peer.clients.remove(it.address, it)
            it.close()
        }
        for (peer in peers.values) for (address in discovered + peer.lan) {
            if (address in peer.clients || peer.clients.size >= 8) continue
            val client = LanClient(address, peer.keys.lanTopic, openSocket,
                onConnected = { scope.launch { if (peers[peer.id] === peer) listener.onReachable(peer.id) } },
                onMessage = { c, data ->
                    scope.launch {
                        val signal = peer.keys.open(data, role.other, peer.keys.lanTopic)
                        if (signal == null) c.close() else {
                            peer.lan += c.address // works, so remember it
                            deliver(peer.id, signal)
                        }
                    }
                },
                onClosed = { c -> scope.launch { peer.clients.remove(c.address, c) } })
            peer.clients[address] = client
            client.start()
        }
    }

    /** Addresses that worked, to be stored and passed to [add] next time. */
    fun lanAddresses(id: String): Set<InetSocketAddress> = peers[id]?.lan.orEmpty()

    fun onNetworkChange() {
        servers.values.forEach { it.reconnect() }
        peers.values.forEach { p -> p.clients.values.toList().forEach { it.close() } }
        connectLan()
    }

    fun send(id: String, signal: Signal) {
        val peer = peers[id] ?: return
        val late = signal.k != Signal.SOUND
        clients(id).filter { it.connected }.forEach { it.send(peer.keys.serverTopic, peer.keys.seal(signal, role, peer.keys.serverTopic), late) }
        val lan = peer.keys.lanTopic
        if (role == Role.BABY) lanServer?.send(lan, peer.keys.seal(signal, role, lan), late)
        // An older baby phone does not know this question, and its silence does not mean that the connection is dead.
        else if (peer.clients.isNotEmpty()) peer.keys.seal(signal, role, lan).let { data -> peer.clients.values.forEach { it.send(data, signal.k != Signal.ASK) } }
    }

    private fun clients(peer: Peer) = urls(peer).mapNotNull { servers[ServerId(it, peer.relayKey)] }
    private fun clients(id: String) = peers[id]?.let(::clients).orEmpty()

    /** Of all servers, so that a connection can also change to another relay. */
    fun iceServers(id: String): List<IceServer> = clients(id).flatMap { ice[it]?.servers.orEmpty() }.distinct()
    /** Null until a server has answered. */
    fun relayOffered(id: String): Boolean? = clients(id).mapNotNull { ice[it]?.relay }.ifEmpty { null }?.any { it }
    fun hasRelay(id: String): Boolean = relayOffered(id) == true
    /** The relay is not just open for everybody. */
    fun keyAccepted(id: String): Boolean = clients(id).any { ice[it]?.run { relay && video == null } == true }
    /** There is a relay for everybody, but it has nothing left at the moment. */
    fun relayPaused(id: String): Boolean = !hasRelay(id) && clients(id).any { ice[it]?.video != null }
    /** What the relay at [relayUrl] lets through for the picture, see [Frame.video]. If it is not known which one: the least of all. */
    fun videoLimit(id: String, relayUrl: String?): Int? {
        val relays = clients(id).mapNotNull { ice[it] }.filter { it.relay }
        return relays.filter { i -> i.servers.any { relayUrl != null && relayUrl in it.urls } }.ifEmpty { relays }.mapNotNull { it.video }.minOrNull()
    }
    fun serverConnected(id: String): Boolean = clients(id).any { it.connected }

    private fun deliver(id: String, signal: Signal) {
        val peer = peers[id] ?: return
        // The emergency path counts by itself, and would push everything else out of this memory.
        if (signal.k == Signal.ASK || signal.k == Signal.SOUND || peer.filter.isNew(signal)) listener.onSignal(id, signal)
    }

    private fun byServerTopic(client: ServerClient, topic: String) =
        peers.values.find { it.keys.serverTopic == topic && client in clients(it) }

    override fun onServerState(client: ServerClient, connected: Boolean) = listener.onStateChanged()

    override fun onPeer(client: ServerClient, topic: String, online: Boolean) {
        val peer = byServerTopic(client, topic) ?: return
        peer.online = online
        if (online) listener.onReachable(peer.id)
    }

    override fun onMessage(client: ServerClient, topic: String, data: String) {
        val peer = byServerTopic(client, topic) ?: return
        deliver(peer.id, peer.keys.open(data, role.other, topic) ?: return)
    }

    override fun onIceServers(client: ServerClient, servers: List<IceServer>, relay: Boolean, video: Int?) {
        ice[client] = Ice(servers, relay, video)
        listener.onStateChanged()
    }

    override fun onVideoLimit(client: ServerClient, video: Int) {
        ice[client] = ice[client]?.copy(video = video) ?: return
        listener.onStateChanged()
    }

    override fun onServerError(client: ServerClient, code: String, topic: String?) =
        listener.onServerError(client.url, code, topic?.let { byServerTopic(client, it)?.id })
}
