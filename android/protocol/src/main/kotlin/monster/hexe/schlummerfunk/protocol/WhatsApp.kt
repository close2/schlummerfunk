package monster.hexe.schlummerfunk.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** WhatsApp has nothing for private apps. There are two ways around: the free service CallMeBot, and Meta's interface for companies. */
object WhatsApp {
    const val CALLMEBOT_PAGE = "https://www.callmebot.com/blog/free-api-whatsapp-messages/"
    const val META_PAGE = "https://developers.facebook.com/documentation/business-messaging/whatsapp/get-started"

    /** For tests. */
    var callMeBot = "https://api.callmebot.com"
    var meta = "https://graph.facebook.com/v23.0"

    /** With the code of the country, both services need it. */
    fun isNumber(text: String) = text.startsWith("+") && isPhoneNumber(text)
    fun isTemplate(text: String) = Regex("[a-z0-9_]{1,512}(:[A-Za-z]{2,3}(_[A-Za-z]{2,4})?)?").matches(text)
    fun isId(text: String) = text.length in 5..30 && text.all { it in '0'..'9' }
    private fun digits(number: String) = number.filter { it in '0'..'9' }

    fun callMeBotUrl(to: String, key: String, text: String) =
        "$callMeBot/whatsapp.php?phone=%2B${digits(to)}&text=${Http.encode(text)}&apikey=${Http.encode(key)}"

    /** CallMeBot also answers with a 2xx status when it refuses: 203 for a wrong key, 201 for a missing number. */
    fun accepted(status: Int, answer: String) = status == 200 && !answer.contains("APIKey is invalid", true) && !answer.trimStart().startsWith("ERROR", true)

    fun metaUrl(from: String) = "$meta/$from/messages"

    /** Without a recent message from the other person, only a template that Meta has approved may be sent. [text] is its only variable. */
    fun metaMessage(to: String, template: String, text: String): String {
        fun s(v: String) = JsonPrimitive(v)
        // Line breaks and many spaces are not allowed in a variable.
        val body = JsonObject(mapOf("type" to s("body"), "parameters" to JsonArray(listOf(JsonObject(mapOf("type" to s("text"), "text" to s(text.trim().replace(Regex("\\s+"), " "))))))))
        return JsonObject(mapOf("messaging_product" to s("whatsapp"), "recipient_type" to s("individual"), "to" to s(digits(to)), "type" to s("template"),
            "template" to JsonObject(mapOf("name" to s(template.substringBefore(':')), "language" to JsonObject(mapOf("code" to s(template.substringAfter(':', "en")))),
                "components" to JsonArray(listOf(body)))))).toString()
    }
}
