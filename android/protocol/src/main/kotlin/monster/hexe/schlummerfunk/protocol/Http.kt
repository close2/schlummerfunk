package monster.hexe.schlummerfunk.protocol

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Small requests to web services. Everything here blocks. */
object Http {
    private const val MAX_BYTES = 512 * 1024

    /** Status and answer. The answer is empty if the status is an error. Null: no connection. */
    fun request(url: String, body: String? = null, headers: Map<String, String> = emptyMap(), type: String = "application/json",
                method: String = if (body == null) "GET" else "POST", follow: Boolean = false): Pair<Int, String>? {
        val c = try { URL(url).openConnection() as HttpURLConnection } catch (_: IOException) { return null } catch (_: RuntimeException) { return null }
        return try {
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
            code to if (code in 200..299) c.inputStream.use(::readLimited) else ""
        } catch (_: IOException) { null } catch (_: RuntimeException) { null }
        finally { c.disconnect() }
    }

    private fun readLimited(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size() + n > MAX_BYTES) throw IOException("too large")
            out.write(buffer, 0, n)
        }
        return out.toString("UTF-8")
    }

    fun encode(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
    fun json(text: String): JsonObject? = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: RuntimeException) { null }
}

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
