package monster.hexe.schlummerfunk.monitor

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.Json
import monster.hexe.schlummerfunk.common.Channel
import monster.hexe.schlummerfunk.common.LogKind
import monster.hexe.schlummerfunk.common.Reach
import monster.hexe.schlummerfunk.protocol.isPhoneNumber

/** Calls or writes to somebody who has no paired phone at hand. */
class Notifier(private val context: Context, private val scope: CoroutineScope, private val log: EventLog) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val telecom: TelecomManager? = context.getSystemService(TelecomManager::class.java)
    /** The latest result of every channel, for the user interface. */
    var results: Map<Channel, Boolean> = emptyMap()
        private set
    private var hanging: Job? = null

    /** During a call Android keeps the microphone from this app. */
    val inCall: Boolean get() = audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION || audio.mode == AudioManager.MODE_RINGTONE

    /**
     * All messages at once, and a call to one person: every [round] to the next one.
     * [done]: whether anything worked. [only]: a test of one channel.
     */
    fun send(reach: Reach, text: String, round: Int, only: Channel? = null, done: (Boolean) -> Unit = {}) {
        val people = reach.contacts.filter { isPhoneNumber(it.number) }
        val jobs = buildList<Pair<Channel, suspend () -> Boolean>> {
            if (reach.telegramToken.isNotEmpty() && reach.telegramChat.isNotEmpty()) add(Channel.TELEGRAM to suspend { telegram(reach, text) })
            if (reach.ntfyUrl.isNotEmpty()) add(Channel.NTFY to suspend { ntfy(reach, text) })
            val signal = people.filter { it.signal }
            if (reach.signalUrl.isNotEmpty() && signal.isNotEmpty()) add(Channel.SIGNAL to suspend { signal(reach, signal.map { clean(it.number) }, text) })
            val sms = people.filter { it.sms }
            // One after the other, and even if one fails the others get theirs.
            if (sms.isNotEmpty()) add(Channel.SMS to suspend { sms.map { sms(clean(it.number), text) }.any { it } })
            val calls = people.filter { it.call }
            if (calls.isNotEmpty()) add(Channel.CALL to suspend { call(clean(calls[round % calls.size].number)) })
        }.filter { only == null || it.first == only }
        if (jobs.isEmpty()) return done(false)
        scope.launch {
            val running = jobs.map { (channel, job) ->
                val result = CompletableDeferred<Boolean>()
                scope.launch {
                    val ok = try { job() } catch (e: RuntimeException) { Diag.log("notify $channel: ${e.javaClass.simpleName}"); false }
                    results = results + (channel to ok)
                    log.add(if (ok) LogKind.NOTIFIED else LogKind.NOTIFY_FAILED, detail = channel.name)
                    result.complete(ok)
                }
                result
            }
            done(running.map { it.await() }.any { it })
        }
    }

    private fun clean(number: String) = number.filter { it.isDigit() || it == '+' }
    private fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** On the loudspeaker, so that the other person hears the child at once. */
    private fun call(number: String): Boolean {
        if (telecom == null || !granted(Manifest.permission.CALL_PHONE)) return false
        if (inCall) return true // somebody is on the phone already
        return try {
            telecom.placeCall(Uri.fromParts("tel", number, null), Bundle().apply { putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true) })
            Diag.log("calling")
            hanging?.cancel()
            hanging = scope.launch { hangUpLater() }
            true
        } catch (e: SecurityException) {
            Diag.log("call refused")
            false
        }
    }

    /** A mailbox must not occupy the line all night. Only this call is ended, never a later one of the user. */
    private suspend fun hangUpLater() {
        var started = false
        for (i in 0 until CALL_MS / 1000) {
            delay(1000)
            if (inCall) started = true else if (started || i > 30) return
        }
        hangUp()
    }

    private fun hangUp() {
        if (!inCall || !granted(Manifest.permission.ANSWER_PHONE_CALLS)) return
        @Suppress("DEPRECATION") try { telecom?.endCall() } catch (_: SecurityException) { }
    }

    private suspend fun sms(number: String, text: String): Boolean {
        if (!granted(Manifest.permission.SEND_SMS)) return false
        val sent = CompletableDeferred<Boolean>()
        val action = "${context.packageName}.SMS_SENT.${System.nanoTime()}"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { sent.complete(resultCode == android.app.Activity.RESULT_OK) }
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(receiver, IntentFilter(action))
        return try {
            val id = SubscriptionManager.getDefaultSmsSubscriptionId()
            @Suppress("DEPRECATION") val manager = if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java)
                .let { if (id >= 0) it.createForSubscriptionId(id) else it } else if (id >= 0) SmsManager.getSmsManagerForSubscriptionId(id) else SmsManager.getDefault()
            val done = PendingIntent.getBroadcast(context, 0, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE)
            val parts = manager.divideMessage(text)
            manager.sendMultipartTextMessage(number, null, parts, ArrayList(parts.map { done }), null)
            withTimeoutOrNull(60_000) { sent.await() } == true
        } finally { context.unregisterReceiver(receiver) }
    }

    private suspend fun telegram(reach: Reach, text: String) = post(telegramUrl(reach.telegramToken, "sendMessage"), json("chat_id" to reach.telegramChat, "text" to text))

    private suspend fun ntfy(reach: Reach, text: String) =
        post(reach.ntfyUrl, text, mapOf("Priority" to "5", "Tags" to "baby", "Title" to "schlummerfunk"), "text/plain; charset=utf-8")

    /** https://github.com/bbernhard/signal-cli-rest-api. Signal itself offers nothing for apps. */
    private suspend fun signal(reach: Reach, to: List<String>, text: String) = post(reach.signalUrl.trimEnd('/') + "/v2/send",
        JsonObject(mapOf("message" to JsonPrimitive(text), "number" to JsonPrimitive(clean(reach.signalFrom)), "recipients" to buildJsonArray { to.forEach { add(JsonPrimitive(it)) } })).toString())

    private fun json(vararg values: Pair<String, String>) = JsonObject(values.associate { it.first to JsonPrimitive(it.second) }).toString()

    private suspend fun post(url: String, body: String, headers: Map<String, String> = emptyMap(), type: String = "application/json"): Boolean {
        repeat(3) { attempt ->
            if (attempt > 0) delay(attempt * 4000L)
            val code = withContext(Dispatchers.IO) { request(url, body, headers, type)?.first }
            Diag.log("notify: answer $code") // never the address: it may contain a key
            if (code in 200..299) return true
            if (code != null && code in 400..499 && code != 429) return false // wrong key or address, again will not help
        }
        return false
    }

    companion object {
        private const val CALL_MS = 5 * 60_000L

        private fun telegramUrl(token: String, method: String) = "https://api.telegram.org/bot${URLEncoder.encode(token, "UTF-8").replace("%3A", ":")}/$method"

        /** Status and answer. Null: no connection. Blocks. */
        private fun request(url: String, body: String?, headers: Map<String, String> = emptyMap(), type: String = "application/json"): Pair<Int, String>? = try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.instanceFollowRedirects = false
            headers.forEach(c::setRequestProperty)
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", type)
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            code to (if (code in 200..299) c.inputStream.use { it.readBytes().decodeToString() } else "").also { c.disconnect() }
        } catch (_: IOException) { null } catch (_: RuntimeException) { null }

        /** Who has written to the bot lately: id and name. Null: the key is wrong or there is no connection. Blocks. */
        fun telegramChats(token: String): List<Pair<String, String>>? {
            val answer = request(telegramUrl(token, "getUpdates"), null)?.takeIf { it.first == 200 }?.second ?: return null
            return try {
                Json.parseToJsonElement(answer).jsonObject["result"]!!.jsonArray.mapNotNull { u ->
                    val chat = u.jsonObject.values.filterIsInstance<JsonObject>().firstNotNullOfOrNull { it["chat"] as? JsonObject } ?: return@mapNotNull null
                    fun text(key: String) = chat[key]?.jsonPrimitive?.contentOrNull
                    (text("id") ?: return@mapNotNull null) to (text("title") ?: listOfNotNull(text("first_name"), text("last_name")).joinToString(" "))
                }.distinctBy { it.first }.reversed()
            } catch (_: RuntimeException) { null }
        }
    }
}
