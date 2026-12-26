package monster.hexe.schlummerfunk.protocol

import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeTest {
    @Test fun brokerAddresses() {
        assertEquals(Broker("homeassistant.local", 1883, false), Broker.parse("homeassistant.local"))
        assertEquals(Broker("192.0.2.7", 1884, false), Broker.parse("192.0.2.7:1884"))
        assertEquals(Broker("example.org", 8883, true), Broker.parse("mqtts://example.org/"))
        assertEquals(Broker("fd00::1", 1883, false), Broker.parse("mqtt://[fd00::1]:1883"))
        for (bad in listOf("", "http://example.org", "a b", "example.org:99999", "user@example.org", "example.org:0")) assertNull(bad, Broker.parse(bad))
    }

    /** Understands just enough to check every byte of the client. */
    private class FakeBroker(private val code: Int = 0) {
        val server = ServerSocket(0)
        val seen = LinkedBlockingQueue<String>()
        @Volatile var socket: Socket? = null
        init { thread(isDaemon = true) { while (!server.isClosed) try { serve(server.accept().also { socket = it }) } catch (_: Exception) { } } }

        private fun InputStream.packet(): Pair<Int, ByteArray>? {
            val type = read(); if (type < 0) return null
            var size = 0; var shift = 0
            while (true) { val b = read(); size = size or ((b and 127) shl shift); shift += 7; if (b < 128) break }
            return type to readNBytes(size)
        }

        private fun serve(s: Socket) {
            while (true) {
                val (type, b) = s.getInputStream().packet() ?: return
                var at = 0
                fun text(): String { val n = (b[at].toInt() and 255 shl 8) or (b[at + 1].toInt() and 255); return String(b, at + 2, n).also { at += 2 + n } }
                when (type) {
                    0x10 -> {
                        val name = text(); val version = b[at++].toInt(); val flags = b[at++].toInt() and 255; at += 2
                        seen += "connect $name $version ${flags.toString(16)} " + generateSequence { if (at < b.size) text() else null }.joinToString(" ")
                        s.getOutputStream().write(byteArrayOf(0x20, 2, 0, code.toByte()))
                    }
                    0x31 -> seen += "publish ${text()} ${String(b, at, b.size - at)}"
                    0xC0 -> { seen += "ping"; s.getOutputStream().write(byteArrayOf(0xD0.toByte(), 0)) }
                    0xE0 -> seen += "bye"
                    else -> seen += "unknown $type"
                }
            }
        }

        fun next(): String? = seen.poll(5, TimeUnit.SECONDS)
        val address get() = Broker("127.0.0.1", server.localPort, false)
    }

    @Test fun mqttTellsTheLatestState() {
        val broker = FakeBroker()
        val states = LinkedBlockingQueue<Mqtt.State>()
        val mqtt = Mqtt(broker.address, "me", "secret", "id", "alive", pingMs = 300, retryMs = 10) { states += it }
        assertEquals("connect MQTT 4 e6 id alive offline me secret", broker.next())
        assertEquals("publish alive online", broker.next())
        val long = "ä".repeat(3000)
        mqtt.publish("a", "1"); assertEquals("publish a 1", broker.next())
        mqtt.publish("a", "1"); mqtt.publish("b", long); assertEquals("nothing twice", "publish b $long", broker.next())
        assertEquals("ping", broker.next()); assertEquals("ping", broker.next())

        broker.socket!!.close()
        generateSequence { broker.next() }.first { it.startsWith("connect") }
        assertEquals("everything again", listOf("publish alive online", "publish a 1", "publish b $long"), List(3) { broker.next() })
        mqtt.close()
        assertEquals(listOf("publish alive offline", "bye"), generateSequence { broker.next() }.filter { it != "ping" }.take(2).toList())
        assertEquals(listOf(Mqtt.State.CONNECTING, Mqtt.State.CONNECTED, Mqtt.State.UNREACHABLE, Mqtt.State.CONNECTING, Mqtt.State.CONNECTED), states.toList())
        broker.server.close()
    }

    @Test fun mqttWrongPassword() {
        val broker = FakeBroker(code = 5)
        val states = LinkedBlockingQueue<Mqtt.State>()
        val mqtt = Mqtt(broker.address, "", "", "id", "alive", retryMs = 60_000) { states += it }
        assertEquals("connect MQTT 4 26 id alive offline", broker.next())
        assertEquals(Mqtt.State.CONNECTING, states.poll(5, TimeUnit.SECONDS)); assertEquals(Mqtt.State.REFUSED, states.poll(5, TimeUnit.SECONDS))
        mqtt.close(); broker.server.close()
    }

    @Test fun homeAssistantFindsTheSensors() {
        val state = HomeState("x1", "Mia & \"Tom\"", noise = true, battery = 80)
        val topics = HomeAssistant.discovery(state, "p1")
        assertEquals(6, topics.size)
        val noise = Json.parseToJsonElement(topics.getValue("homeassistant/binary_sensor/schlummerfunk_x1/noise/config")).jsonObject
        assertEquals("schlummerfunk/x1/state", noise.text("state_topic")); assertEquals("schlummerfunk/p1/alive", noise.text("availability_topic"))
        assertEquals("sound", noise.text("device_class")); assertEquals("schlummerfunk_mia_tom_noise", noise.text("object_id"))
        assertEquals("Mia & \"Tom\"", noise["device"]!!.jsonObject.text("name"))
        assertEquals("""{"noise":true,"motion":false,"listening":false,"battery":80,"charging":null,"problem":"none"}""", state.json().toString())
    }

    @Test fun eventsForChangesOnly() {
        val calm = HomeState("x", "Mia", listening = true, battery = 80, charging = true)
        assertEquals(listOf("listening"), HomeEvents.changes(null, calm))
        assertEquals(emptyList<String>(), HomeEvents.changes(calm, calm.copy(battery = 79)))
        assertEquals(listOf("noise", "motion"), HomeEvents.changes(calm, calm.copy(noise = true, motion = true)))
        assertEquals(listOf("quiet"), HomeEvents.changes(calm.copy(noise = true, motion = true), calm))
        assertEquals(listOf("not_listening", "problem", "not_charging"), HomeEvents.changes(calm, calm.copy(listening = false, problem = "connection", charging = false)))
        val m = Json.parseToJsonElement(HomeEvents.message("noise", calm, "Pixel")).jsonObject
        assertEquals("noise", m.text("event")); assertEquals("Mia", m.text("baby")); assertEquals("Pixel", m.text("phone"))
    }

    @Test fun webhooks() {
        for (good in listOf("https://example.org/x", "http://homeassistant.local:8123/api/webhook/abc", "http://192.168.1.4/")) assertTrue(good, Webhook.isUrl(good))
        for (bad in listOf("", "ftp://x/", "http://me:pw@host/", "homeassistant.local")) assertFalse(bad, Webhook.isUrl(bad))
        assertNull("unencrypted into the internet", Webhook.send("http://192.0.2.7/", "{}"))
        val server = ServerSocket(0)
        val got = LinkedBlockingQueue<String>()
        thread(isDaemon = true) {
            server.accept().use { s ->
                val text = StringBuilder()
                while (!text.endsWith("}")) text.append(s.getInputStream().read().toChar())
                got += text.toString()
                s.getOutputStream().write("HTTP/1.1 204 No Content\r\n\r\n".toByteArray())
            }
        }
        assertEquals(204, Webhook.send("http://127.0.0.1:${server.localPort}/hook?a=b", """{"event":"test"}"""))
        assertTrue(got.poll(5, TimeUnit.SECONDS)!!.startsWith("POST /hook?a=b HTTP/1.1\r\nHost: 127.0.0.1:${server.localPort}\r\n"))
        server.close()
    }
}
