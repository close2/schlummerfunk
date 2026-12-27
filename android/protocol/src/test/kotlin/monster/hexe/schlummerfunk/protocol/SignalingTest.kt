package monster.hexe.schlummerfunk.protocol

import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class SignalingTest {
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(executor.asCoroutineDispatcher())
    private val key = PairKeys(ByteArray(32) { 7 })
    private val servers = mutableListOf<Process>()
    private val open = mutableListOf<Phone>()

    private inner class Phone(val role: Role, known: Map<String, List<String>> = emptyMap()) : Signaling.Listener {
        val others = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
        val signals = CopyOnWriteArrayList<Signal>()
        val errors = CopyOnWriteArrayList<String>()
        val errorIds = CopyOnWriteArrayList<String?>()
        @Volatile var reachable = 0
        val signaling = Signaling(scope, role, this, known = known)
        private val sequence = SignalSequence()
        init { open += this }
        override fun onSignal(id: String, signal: Signal) { signals += signal; check(signal.k != "bad") { "a fault" } }
        override fun onReachable(id: String) { reachable++ }
        override fun onStateChanged() {}
        override fun onOtherServers(url: String, others: List<String>) { this.others[url] = others }
        override fun onServerError(url: String, code: String, id: String?) { errors += code; errorIds += id }
        fun send(k: String) = onThread { signaling.send("p", sequence.number(Signal(k, 1, 1, role.wire))) }
    }

    private fun <T> onThread(block: () -> T): T = runBlocking { withContext(scope.coroutineContext) { block() } }

    private fun eventually(what: String, ms: Long = 8000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!check()) {
            assertTrue("timeout: $what", System.currentTimeMillis() < end)
            Thread.sleep(20)
        }
    }

    @After fun close() {
        onThread { open.forEach { it.signaling.close() } }
        scope.cancel(); executor.shutdown(); servers.forEach { it.destroy() }
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun startServer(port: Int, vararg env: Pair<String, String>): Process {
        val binary = System.getenv("SF_TEST_SERVER_BINARY")
        assumeTrue("SF_TEST_SERVER_BINARY is not set", binary != null && File(binary).canExecute())
        val server = ProcessBuilder(binary).apply {
            environment() += mapOf("SF_LISTEN" to "127.0.0.1:$port", "SF_STUN_LISTEN" to "127.0.0.1:${freePort()}") + env
            redirectErrorStream(true); redirectOutput(ProcessBuilder.Redirect.DISCARD)
        }.start()
        servers += server
        eventually("server starts") {
            try { URI("http://127.0.0.1:$port/healthz").toURL().readText() == "ok\n" } catch (_: java.io.IOException) { false }
        }
        return server
    }

    /** Sound for some seconds through the real server and the LAN. */
    @Test fun emergencyPath() {
        val url = "ws://127.0.0.1:${freePort().also { startServer(it) }}"
        val baby = Phone(Role.BABY); val parent = Phone(Role.PARENT)
        val port = onThread { baby.signaling.listen(0).also { baby.signaling.add("p", key, url, null) } }
        onThread { parent.signaling.add("p", key, url, null, listOf(InetSocketAddress("127.0.0.1", port))) }
        eventually("both online") { baby.reachable > 0 && parent.reachable > 1 }
        onThread { parent.signaling.setUrgent("p", true) }
        val asker = BackupAsker(); val sender = BackupSender()
        val start = System.currentTimeMillis()
        fun now() = System.currentTimeMillis() - start + 1
        asker.start(now())
        var sent = 0; var heard = 0; var seenByBaby = 0; var seenByParent = 0
        val sound = OpusPackets.join(List(50) { ByteArray(60) { 1 } })!!
        while (now() < 5000) {
            asker.tick(now())?.let { onThread { parent.signaling.send("p", it) } }
            Thread.sleep(50)
            while (seenByBaby < baby.signals.size) {
                val ask = baby.signals[seenByBaby++]
                if (sender.onAsk(now(), ask) == BackupSender.Reply.GREETING) onThread { baby.signaling.send("p", sender.greeting(ask)) }
            }
            if (sender.active(now()) && now() / 500 > sent) { sent = (now() / 500).toInt(); onThread { baby.signaling.send("p", sender.sound(now(), emptyList(), sound)) } }
            while (seenByParent < parent.signals.size) {
                val s = parent.signals[seenByParent++]
                if (asker.accepts(now(), s) && s.opus?.let(OpusPackets::decode)?.size == 50) heard++
            }
        }
        assertTrue("$heard messages", heard > 6)
        assertTrue("both ways are used", parent.signals.size > heard * 3 / 2)
        assertTrue(onThread { parent.signaling.serverAnswers("p") })
        servers.forEach { it.destroy() }
        eventually("the server no longer answers") { !onThread { parent.signaling.serverAnswers("p") } }
    }

    @Test fun lanOnly() {
        val baby = Phone(Role.BABY); val parent = Phone(Role.PARENT)
        val port = onThread { baby.signaling.listen(0).also { baby.signaling.add("p", key, "", null) } }
        onThread { parent.signaling.add("p", key, "", null, listOf(InetSocketAddress("127.0.0.1", port))) }
        eventually("reachable") { parent.reachable > 0 && baby.reachable > 0 }
        parent.send("hello")
        eventually("hello") { baby.signals.any { it.k == "hello" } }
        baby.send("offer")
        eventually("offer") { parent.signals.any { it.k == "offer" } }

        // The baby phone restarts the network: the parent connects again.
        onThread { parent.signaling.onNetworkChange() }
        eventually("again") { onThread { parent.signaling.connectLan() }; parent.send("again"); baby.signals.any { it.k == "again" } }
    }

    @Test fun oneFaultDoesNotEndTheConnection() {
        val port = freePort()
        startServer(port)
        val baby = Phone(Role.BABY); val parent = Phone(Role.PARENT)
        for (p in listOf(baby, parent)) onThread { p.signaling.add("p", key, "ws://127.0.0.1:$port", null) }
        eventually("reachable") { parent.reachable > 0 && baby.reachable > 0 }
        parent.send("bad")
        eventually("fault") { baby.signals.any { it.k == "bad" } && baby.errors.isNotEmpty() }
        parent.send("good")
        eventually("goes on") { baby.signals.any { it.k == "good" } }
    }

    /** The first server names a second one. Either may fail, also before the phones are started again. */
    @Test fun anotherServerTakesOver() {
        val a = freePort(); val b = freePort()
        val urlA = "ws://127.0.0.1:$a"; val urlB = "ws://127.0.0.1:$b"
        val relay = arrayOf("SF_RELAY_KEYS" to "a-relay-key-for-tests", "SF_RELAY_PUBLIC_IP" to "203.0.113.5")
        val first = startServer(a, "SF_OTHER_SERVERS" to urlB, *relay)
        val second = startServer(b, *relay)
        val baby = Phone(Role.BABY); val parent = Phone(Role.PARENT)
        for (p in listOf(baby, parent)) onThread { p.signaling.add("p", key, urlA, "a-relay-key-for-tests") }
        eventually("both know the second one") { listOf(baby, parent).all { it.others[urlA] == listOf(urlB) } }
        fun relays(p: Phone) = onThread { p.signaling.iceServers("p").count { it.credential != null } }
        eventually("relays of both servers") { relays(baby) == 2 && relays(parent) == 2 }
        parent.send("one")
        eventually("arrives") { baby.signals.any { it.k == "one" } }
        Thread.sleep(300)
        assertEquals("only once", 1, baby.signals.count { it.k == "one" })

        first.destroy(); first.waitFor()
        parent.send("two")
        eventually("the second one works at once", 1000) { baby.signals.any { it.k == "two" } }
        assertTrue(onThread { parent.signaling.serverConnected("p") && parent.signaling.hasRelay("p") })

        val late = Phone(Role.PARENT, parent.others.toMap())
        onThread { parent.signaling.close(); late.signaling.add("p", key, urlA, null) }
        eventually("a new start without the first one") { late.reachable > 0 }

        startServer(a, *relay)
        eventually("the operator has removed the second one", 20_000) { late.others[urlA] == emptyList<String>() && baby.others[urlA] == emptyList<String>() }
        second.destroy()
        eventually("everything goes over the first one again", 20_000) { late.signaling.let { s -> onThread { s.serverConnected("p") } }.also { late.send("three") } && baby.signals.any { it.k == "three" } }
    }

    @Test fun strangersOnTheLanAreThrownOut() {
        val got = CopyOnWriteArrayList<String>()
        val lan = LanServer(0, { it == key.lanTopic }, { t, d -> (key.open(d, Role.PARENT, t) != null).also { ok -> if (ok) got += d } }, {}, firstMessageMs = 500)
        fun talk(vararg lines: String): Boolean = Socket("127.0.0.1", lan.port).use { s ->
            s.soTimeout = 3000
            s.getOutputStream().write(lines.joinToString("") { it + "\n" }.toByteArray())
            try { while (s.getInputStream().read() >= 0) { /* skip pings */ }; true } catch (_: java.net.SocketTimeoutException) { false } catch (_: java.io.IOException) { true }
        }
        assertTrue("wrong topic", talk("""{"t":"join","topic":"x"}"""))
        assertTrue("no key", talk(Frame("join", topic = key.lanTopic).encode(), Frame("msg", data = "AAAA").encode()))
        assertTrue("says nothing", talk())
        assertTrue("only noise", talk("x".repeat(70_000)))
        // One byte now and then must not keep a place forever.
        java.net.Socket("127.0.0.1", lan.port).use { s ->
            var alive = true
            val end = System.nanoTime() + 5_000_000_000
            while (alive && System.nanoTime() < end) try { s.getOutputStream().write('x'.code); Thread.sleep(100) } catch (_: java.io.IOException) { alive = false }
            assertFalse("slow noise", alive)
        }
        assertTrue(got.isEmpty())
        // Flooding idle unauthenticated sockets must not lock out a paired phone.
        val flood = List(30) { Socket("127.0.0.1", lan.port) }
        try {
            val good = Frame("msg", data = key.seal(Signal("hello", sid = "a"), Role.PARENT, key.lanTopic))
            assertFalse("a paired phone may stay", talk(Frame("join", topic = key.lanTopic).encode(), good.encode()))
            assertEquals(1, got.size)
        } finally {
            flood.forEach { try { it.close() } catch (_: java.io.IOException) { } }
        }
        lan.close()
    }

    @Test fun throughTheServer() {
        val port = freePort()
        startServer(port, "SF_RELAY_KEYS" to "0123456789abcdef", "SF_RELAY_PUBLIC_IP" to "203.0.113.5")
        val url = "ws://127.0.0.1:$port"
        val baby = Phone(Role.BABY); val parent = Phone(Role.PARENT)
        onThread { baby.signaling.add("p", key, url, "0123456789abcdef"); parent.signaling.add("p", key, url, "wrong") }
        eventually("both online") { baby.reachable > 0 && parent.reachable > 0 }
        parent.send("hello"); eventually("hello") { baby.signals.any { it.k == "hello" } }
        baby.send("offer"); eventually("offer") { parent.signals.any { it.k == "offer" } }
        eventually("ice servers") { onThread { baby.signaling.iceServers("p").size == 2 && parent.signaling.iceServers("p").size == 1 } }
        assertTrue(onThread { baby.signaling.hasRelay("p") }); assertFalse(onThread { parent.signaling.hasRelay("p") })
        assertTrue("bad-relay-key" in parent.errors)

        // A second device taking the baby phone's place reports "replaced" with the peer id.
        val hijacker = Phone(Role.BABY)
        onThread { hijacker.signaling.add("p", key, url, null) }
        eventually("replaced reports peer id") { "replaced" in baby.errors && "p" in baby.errorIds }
        val babyBefore = baby.reachable
        val parentBefore = parent.reachable
        onThread { hijacker.signaling.remove("p"); baby.signaling.joinAgain("p") }
        eventually("rejoined") { baby.reachable > babyBefore && parent.reachable > parentBefore }

        // The server restarts: both come back without help.
        val before = parent.reachable
        servers.single().run { destroy(); waitFor() }
        startServer(port)
        eventually("reconnect", 20_000) { parent.reachable > before }
        parent.send("again"); eventually("again") { baby.signals.any { it.k == "again" } }
    }

    @Test fun relayKeyEnteredLater() {
        val port = freePort()
        startServer(port, "SF_RELAY_KEYS" to "a-relay-key-for-tests", "SF_RELAY_PUBLIC_IP" to "203.0.113.5")
        val url = "ws://127.0.0.1:$port"
        val baby = Phone(Role.BABY); val parent = Phone(Role.PARENT)
        val lan = onThread { baby.signaling.listen(0).also { baby.signaling.add("p", key, url, null); baby.signaling.add("q", PairKeys(ByteArray(32)), url, null) } }
        onThread { parent.signaling.add("p", key, url, null, listOf(InetSocketAddress("127.0.0.1", lan))) }
        eventually("no relay") { onThread { baby.signaling.relayOffered("p") == false && parent.signaling.relayOffered("p") == false } }
        onThread { baby.signaling.setRelayKey("p", "this-is-the-wrong-key") }
        eventually("refused") { "bad-relay-key" in baby.errors }
        onThread { baby.signaling.setRelayKey("p", "a-relay-key-for-tests"); parent.signaling.setRelayKey("p", "a-relay-key-for-tests") }
        eventually("relay") { onThread { baby.signaling.hasRelay("p") && parent.signaling.hasRelay("p") } }
        assertFalse("another pair keeps its own", onThread { baby.signaling.hasRelay("q") })
        parent.send("hello"); eventually("hello") { baby.signals.any { it.k == "hello" } }
        // Also without the local network.
        val direct = parent.reachable
        onThread { baby.signaling.setRelayKey("p", null) }
        eventually("comes back") { parent.reachable > direct && onThread { baby.signaling.relayOffered("p") == false } }
    }

    /** A relay for everybody, on servers that have used nothing, 95 % and all of what they may use in a month. */
    @Test fun relayForEverybody() {
        val month = java.time.YearMonth.now(java.time.ZoneOffset.UTC)
        fun phone(usedGb: Int): Phone {
            val port = freePort()
            val file = File.createTempFile("relay", ".json").apply { deleteOnExit(); writeText("""{"month":"$month","monthBytes":${usedGb}000000000}""") }
            startServer(port, "SF_RELAY_OPEN" to "true", "SF_RELAY_MONTHLY_GB" to "1000", "SF_STATE_FILE" to file.path,
                "SF_RELAY_KEYS" to "a-relay-key-for-tests", "SF_RELAY_PUBLIC_IP" to "203.0.113.5")
            return Phone(Role.BABY).also { p ->
                onThread { p.signaling.add("p", key, "ws://127.0.0.1:$port", null); p.signaling.add("owner", PairKeys(ByteArray(32)), "ws://127.0.0.1:$port", "a-relay-key-for-tests") }
                eventually("answer") { onThread { p.signaling.relayOffered("p") != null && p.signaling.relayOffered("owner") != null } }
            }
        }
        for ((used, limit) in listOf(0 to 1000, 950 to 0, 1000 to null)) phone(used).signaling.let { s ->
            onThread {
                assertEquals("$used GB", limit != null, s.hasRelay("p"))
                assertEquals("$used GB", limit == null, s.relayPaused("p"))
                assertEquals("$used GB", limit, s.videoLimit("p", null))
                assertFalse(s.keyAccepted("p"))
                // The owner has no limits.
                assertTrue("$used GB", s.keyAccepted("owner") && !s.relayPaused("owner"))
                assertEquals(null, s.videoLimit("owner", "turn:203.0.113.5:3478?transport=udp"))
            }
        }
    }

    @Test fun lanAndServerTogetherDeliverOnce() {
        val port = freePort()
        startServer(port)
        val url = "ws://127.0.0.1:$port"
        val baby = Phone(Role.BABY); val parent = Phone(Role.PARENT)
        val lan = onThread { baby.signaling.listen(0).also { baby.signaling.add("p", key, url, null) } }
        onThread { parent.signaling.add("p", key, url, null, listOf(InetSocketAddress("127.0.0.1", lan))) }
        eventually("both ways") { parent.reachable >= 2 }
        repeat(20) { parent.send("m$it") }
        eventually("all") { baby.signals.size >= 20 }
        Thread.sleep(300)
        assertEquals((0 until 20).map { "m$it" }, baby.signals.map { it.k })
    }
}
