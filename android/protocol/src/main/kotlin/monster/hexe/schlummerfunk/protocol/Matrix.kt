package monster.hexe.schlummerfunk.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The app writes with a Matrix account of its own, into a room with one other person. */
object Matrix {
    enum class Problem { SERVER, LOGIN, BUSY, INVITE }

    /** [ownLogin]: the key was made for this app and is worthless afterwards. */
    data class Access(val url: String, val token: String, val room: String, val ownLogin: Boolean)
    class Failed(val problem: Problem) : Exception(problem.name)

    private const val API = "/_matrix/client/v3"

    /** @name:server */
    fun isId(text: String) = text.length <= 255 && Regex("@[^:\\s/]+:[A-Za-z0-9.-]+(:\\d{1,5})?").matches(text)

    fun isHomeserverUrl(text: String): Boolean = isWebLink(text) && try {
        java.net.URI(text).let { it.rawQuery == null && it.rawFragment == null }
    } catch (_: java.net.URISyntaxException) { false }

    /** The address of the server that [id] belongs to. */
    fun server(id: String): String {
        val name = "https://" + id.substringAfter(':')
        val answer = Http.request("$name/.well-known/matrix/client", follow = true)?.takeIf { it.first == 200 }?.second
        val url = (answer?.let(Http::json)?.get("m.homeserver") as? JsonObject)?.text("base_url")?.trimEnd('/')
        return url?.takeIf(::isHomeserverUrl) ?: name
    }

    /** Logs in as [bot] and invites [to] to a new room. [secret]: password or access token. */
    @Throws(Failed::class)
    fun connect(bot: String, secret: String, to: String, url: String = server(bot)): Access {
        val login = JsonObject(mapOf("type" to JsonPrimitive("m.login.password"), "password" to JsonPrimitive(secret),
            "identifier" to JsonObject(mapOf("type" to JsonPrimitive("m.id.user"), "user" to JsonPrimitive(bot))),
            "initial_device_display_name" to JsonPrimitive("schlummerfunk")))
        val (status, answer) = Http.request("$url$API/login", login.toString()) ?: throw Failed(Problem.SERVER)
        var token = if (status == 200) Http.json(answer)?.text("access_token") else null
        val ownLogin = token != null
        if (token == null) {
            if (status == 429) throw Failed(Problem.BUSY)
            if (status >= 500) throw Failed(Problem.SERVER)
            val who = Http.request("$url$API/account/whoami", headers = auth(secret)) ?: throw Failed(Problem.SERVER)
            if (who.first != 200) throw Failed(if (status == 404 && who.first == 404) Problem.SERVER else Problem.LOGIN)
            token = secret
        }
        val room = JsonObject(mapOf("preset" to JsonPrimitive("trusted_private_chat"), "is_direct" to JsonPrimitive(true),
            "name" to JsonPrimitive("schlummerfunk"), "invite" to JsonArray(listOf(JsonPrimitive(to)))))
        val made = Http.request("$url$API/createRoom", room.toString(), auth(token))
        val id = made?.takeIf { it.first == 200 }?.second?.let(Http::json)?.text("room_id")
        if (id == null) {
            if (ownLogin) logout(url, token)
            throw Failed(if (made == null) Problem.SERVER else if (made.first == 429) Problem.BUSY else Problem.INVITE)
        }
        return Access(url, token, id, ownLogin)
    }

    /** [to] has accepted the invitation. Null: unknown. */
    fun joined(url: String, token: String, room: String, to: String): Boolean? =
        Http.request("$url$API/rooms/${Http.encode(room)}/joined_members", headers = auth(token))?.takeIf { it.first == 200 }
            ?.second?.let(Http::json)?.get("joined")?.let { it is JsonObject && to in it }

    fun logout(url: String, token: String) { Http.request("$url$API/logout", "{}", auth(token)) }

    fun auth(token: String) = mapOf("Authorization" to "Bearer $token")
    /** The same [id] again is the same message, so that a repeated request does not send it twice. */
    fun sendUrl(url: String, room: String, id: String) = "$url$API/rooms/${Http.encode(room)}/send/m.room.message/${Http.encode(id)}"
    /** Mentions [to], so that it also rings if the room is set to mentions only. */
    fun message(to: String, text: String) = JsonObject(mapOf("msgtype" to JsonPrimitive("m.text"), "body" to JsonPrimitive(text),
        "m.mentions" to JsonObject(mapOf("user_ids" to JsonArray(listOf(JsonPrimitive(to))))))).toString()
    fun roomLink(room: String) = "https://matrix.to/#/" + Http.encode(room)
}
