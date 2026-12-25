package monster.hexe.schlummerfunk.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The user's own bot. A bot can only write to people who have pressed "Start" in its chat, or to groups it is in. */
object Telegram {
    /** For tests. */
    var api = "https://api.telegram.org"

    /** Part of the link to the bot. Whoever starts the bot with it is the right person. */
    val code: String = newCode()

    /** Cannot be guessed. */
    fun newCode() = Crypto.randomBytes(12).joinToString("") { "%02x".format(it) }

    /** [mine]: this chat was started with the link of this app. */
    data class Chat(val id: String, val name: String, val mine: Boolean)

    fun isToken(text: String) = Regex("\\d+:[A-Za-z0-9_-]{20,}").matches(text)
    fun link(bot: String) = "https://t.me/$bot?start=$code"
    fun url(token: String, method: String) = "$api/bot${Http.encode(token).replace("%3A", ":")}/$method"
    fun message(chat: String, text: String) = JsonObject(mapOf("chat_id" to JsonPrimitive(chat), "text" to JsonPrimitive(text))).toString()

    /** Name of the bot, without @. Null: no connection. Empty: Telegram does not know the key. */
    fun bot(token: String): String? {
        val (status, answer) = Http.request(url(token, "getMe")) ?: return null
        if (status == 401 || status == 404) return ""
        return (Http.json(answer)?.get("result") as? JsonObject)?.text("username")
    }

    /** Who has written to the bot in the last 24 hours, latest first. Null: no connection. */
    fun chats(token: String): List<Chat>? = Http.request(url(token, "getUpdates"))?.takeIf { it.first == 200 }?.let { parse(it.second, code) }

    fun parse(answer: String, code: String): List<Chat>? {
        val updates = Http.json(answer)?.get("result") as? JsonArray ?: return null
        val all = updates.mapNotNull { u ->
            val event = (u as? JsonObject)?.values?.filterIsInstance<JsonObject>()?.firstOrNull { it["chat"] is JsonObject } ?: return@mapNotNull null
            val chat = event["chat"] as JsonObject
            val id = chat.text("id") ?: return@mapNotNull null
            val name = chat.text("title") ?: listOfNotNull(chat.text("first_name"), chat.text("last_name")).joinToString(" ")
            Chat(id, name.take(60).ifEmpty { id }, event.text("text")?.startsWith("/start") == true && event.text("text")!!.trim().endsWith(" $code"))
        }.reversed()
        val mine = all.filter { it.mine }.map { it.id }.toSet()
        return all.distinctBy { it.id }.map { it.copy(mine = it.id in mine) }
    }
}
