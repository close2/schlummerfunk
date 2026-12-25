package monster.hexe.schlummerfunk.protocol

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Small requests to web services. Everything here blocks. */
object Http {
    /** Status and answer. The answer is empty if the status is an error. Null: no connection. */
    fun request(url: String, body: String? = null, headers: Map<String, String> = emptyMap(), type: String = "application/json",
                method: String = if (body == null) "GET" else "POST", follow: Boolean = false): Pair<Int, String>? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.instanceFollowRedirects = follow
        c.requestMethod = method
        headers.forEach(c::setRequestProperty)
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", type)
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        code to (if (code in 200..299) c.inputStream.use { it.readBytes().decodeToString() } else "").also { c.disconnect() }
    } catch (_: IOException) { null } catch (_: RuntimeException) { null }

    fun encode(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
    fun json(text: String): JsonObject? = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: RuntimeException) { null }
}

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
