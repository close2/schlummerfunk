package monster.hexe.schlummerfunk.protocol

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URISyntaxException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** What a smart home learns about one baby. Never sound, pictures or addresses. [id] is random and stays the same. */
data class HomeState(
    val id: String,
    val name: String,
    val noise: Boolean = false,
    val motion: Boolean = false,
    /** Phones are connected and the microphone works, so silence really means silence. */
    val listening: Boolean = false,
    val battery: Int? = null,
    val charging: Boolean? = null,
    /** [AlarmReason] in small letters. */
    val problem: String? = null,
) {
    fun json(): JsonObject = buildJsonObject {
        put("noise", noise); put("motion", motion); put("listening", listening)
        put("battery", battery); put("charging", charging); put("problem", problem ?: "none")
    }
}

/** The topics of Home Assistant: https://www.home-assistant.io/integrations/mqtt/#mqtt-discovery */
object HomeAssistant {
    private const val ROOT = "schlummerfunk"
    fun aliveTopic(phone: String) = "$ROOT/$phone/alive"
    fun stateTopic(state: HomeState) = "$ROOT/${state.id}/state"

    /** Announces the sensors of one baby, so that nobody has to write a configuration. */
    fun discovery(state: HomeState, phone: String): Map<String, String> {
        fun sensor(platform: String, key: String, name: String, template: String, more: JsonObjectBuilder.() -> Unit = {}) =
            "homeassistant/$platform/${ROOT}_${state.id}/$key/config" to buildJsonObject {
                put("name", name)
                put("unique_id", "${ROOT}_${state.id}_$key")
                put("object_id", "${ROOT}_${state.name}_$key".lowercase().replace(Regex("[^a-z0-9]+"), "_"))
                put("state_topic", stateTopic(state))
                put("availability_topic", aliveTopic(phone))
                put("value_template", template)
                putJsonObject("device") {
                    putJsonArray("identifiers") { add("${ROOT}_${state.id}") }
                    put("name", state.name)
                    put("manufacturer", "schlummerfunk")
                    put("model", "schlummerfunk")
                }
                more()
            }.toString()
        fun flag(key: String, name: String, kind: String?) = sensor("binary_sensor", key, name, "{{ 'ON' if value_json.$key else 'OFF' }}") {
            kind?.let { put("device_class", it) }
        }
        return mapOf(
            flag("noise", "Noise", "sound"), flag("motion", "Motion", "motion"), flag("listening", "Listening", "running"), flag("charging", "Charging", "battery_charging"),
            sensor("sensor", "battery", "Battery", "{{ value_json.battery }}") { put("device_class", "battery"); put("unit_of_measurement", "%"); put("entity_category", "diagnostic") },
            sensor("sensor", "problem", "Problem", "{{ value_json.problem }}"),
        )
    }
}

/** For a webhook: one message for everything that has changed. */
object HomeEvents {
    fun message(event: String, state: HomeState?, phone: String): String = buildJsonObject {
        put("event", event)
        put("phone", phone)
        if (state != null) {
            put("baby", state.name)
            state.json().forEach { (k, v) -> put(k, v) }
        }
    }.toString()

    /** Names of the events between two states of the same baby. The battery alone is not worth a message. */
    fun changes(old: HomeState?, new: HomeState): List<String> = listOfNotNull(
        (if (new.noise) "noise" else "quiet").takeIf { (old?.noise ?: false) != new.noise },
        "motion".takeIf { new.motion && old?.motion != true },
        (if (new.listening) "listening" else "not_listening").takeIf { (old?.listening ?: false) != new.listening },
        (if (new.problem != null) "problem" else "no_problem").takeIf { old?.problem != new.problem },
        (if (new.charging == true) "charging" else "not_charging").takeIf { old?.charging != null && new.charging != null && old.charging != new.charging },
    )
}

object Webhook {
    /** Without encryption only in the own network, where most smart homes offer nothing else. */
    fun isUrl(text: String): Boolean = isWebLink(text) || text.length <= 2000 && try {
        URI(text).let { it.scheme.equals("http", true) && !it.host.isNullOrEmpty() && it.userInfo == null }
    } catch (_: URISyntaxException) { false }

    private fun isLocal(a: InetAddress) = a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress ||
        a.address.size == 16 && (a.address[0].toInt() and 0xfe) == 0xfc

    /** Blocks. Returns the status, or null if nobody answers. */
    fun send(url: String, json: String): Int? = if (isWebLink(url)) Http.request(url, json)?.first else try { plain(URI(url), json) } catch (_: IOException) { null } catch (_: RuntimeException) { null }

    /** Android forbids unencrypted requests for the whole app or not at all, so this one is made by hand, and stays in the own network. */
    private fun plain(uri: URI, json: String): Int? {
        val port = if (uri.port > 0) uri.port else 80
        val address = InetAddress.getAllByName(uri.host.removeSurrounding("[", "]")).firstOrNull(::isLocal) ?: return null
        Socket().use { s ->
            s.connect(InetSocketAddress(address, port), 10_000)
            s.soTimeout = 15_000
            val body = json.toByteArray()
            val path = (uri.rawPath.orEmpty().ifEmpty { "/" }) + (uri.rawQuery?.let { "?$it" } ?: "")
            s.getOutputStream().write(("POST $path HTTP/1.1\r\nHost: ${uri.host}:$port\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray() + body)
            val line = java.io.ByteArrayOutputStream()
            val input = s.getInputStream()
            while (line.size() < 200) {
                val c = input.read()
                if (c < 0 || c == '\n'.code) break
                line.write(c)
            }
            return Regex("""HTTP/1\.[01] (\d{3})\b.*""").matchEntire(line.toString("UTF-8").trim())?.groupValues?.get(1)?.toInt()
        }
    }
}
