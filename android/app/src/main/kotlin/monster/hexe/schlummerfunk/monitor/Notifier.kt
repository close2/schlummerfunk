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
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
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
import monster.hexe.schlummerfunk.common.Channel
import monster.hexe.schlummerfunk.common.LogKind
import monster.hexe.schlummerfunk.common.Reach
import monster.hexe.schlummerfunk.protocol.Http
import monster.hexe.schlummerfunk.protocol.Matrix
import monster.hexe.schlummerfunk.protocol.Telegram
import monster.hexe.schlummerfunk.protocol.WhatsApp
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

    /** This app itself has placed the call. */
    val calling: Boolean get() = hanging?.isActive == true && inCall

    /**
     * All messages at once, and a call to one person: every [round] to the next one.
     * [done]: whether anything worked. [only]: a test of one channel. [calls]: false if only messages are wanted.
     * [quietly]: the child sleeps next to this phone, so the call is as quiet as Android allows.
     */
    fun send(reach: Reach, text: String, round: Int, only: Channel? = null, calls: Boolean = true, quietly: Boolean = false, done: (Boolean) -> Unit = {}) {
        val people = reach.contacts.filter { isPhoneNumber(it.number) }
        val jobs = buildList<Pair<Channel, suspend () -> Boolean>> {
            if (reach.telegram) add(Channel.TELEGRAM to suspend { telegram(reach, text) })
            if (reach.ntfyUrl.isNotEmpty()) add(Channel.NTFY to suspend { ntfy(reach, text) })
            if (reach.matrixRoom.isNotEmpty()) add(Channel.MATRIX to suspend { matrix(reach, text) })
            if (reach.whatsapp) add(Channel.WHATSAPP to suspend { whatsapp(reach, text) })
            val signal = people.filter { it.signal }
            if (reach.signalUrl.isNotEmpty() && signal.isNotEmpty()) add(Channel.SIGNAL to suspend { signal(reach, signal.map { clean(it.number) }, text) })
            val sms = people.filter { it.sms }
            // One after the other, and even if one fails the others get theirs.
            if (sms.isNotEmpty()) add(Channel.SMS to suspend { sms.map { sms(clean(it.number), text) }.any { it } })
            val called = people.filter { calls && it.call }
            if (called.isNotEmpty()) add(Channel.CALL to suspend { call(clean(called[round % called.size].number), quietly) })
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
    private fun call(number: String, quietly: Boolean): Boolean {
        if (telecom == null || !granted(Manifest.permission.CALL_PHONE)) return false
        if (inCall) return true // somebody is on the phone already
        return try {
            telecom.placeCall(Uri.fromParts("tel", number, null), Bundle().apply { putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true) })
            Diag.log("calling")
            hanging?.cancel()
            hanging = scope.launch { hangUpLater(quietly) }
            true
        } catch (e: SecurityException) {
            Diag.log("call refused")
            false
        }
    }

    /** A mailbox must not occupy the line all night. Only this call is ended, never a later one of the user. */
    private suspend fun hangUpLater(quietly: Boolean) {
        var startedAt = 0L
        var before: Int? = null
        val least = audio.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL)
        val begin = SystemClock.elapsedRealtime()
        try {
            while (true) {
                delay(100)
                val now = SystemClock.elapsedRealtime()
                if (now - begin > CALL_MS) return hangUp()
                if (!inCall) { if (startedAt != 0L || now - begin > 30_000) return else continue }
                if (startedAt == 0L) startedAt = now
                // Every output has its own volume, and the loudspeaker is switched on a moment later. After that somebody may turn it up.
                if (quietly && now - startedAt < 15_000) {
                    val volume = audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                    if (volume > least) {
                        if (before == null) before = volume
                        callVolume(least)
                    }
                }
            }
        } finally { before?.let { if (!inCall) callVolume(it) } }
    }

    private fun callVolume(volume: Int) = try {
        audio.setStreamVolume(AudioManager.STREAM_VOICE_CALL, volume, 0)
    } catch (e: SecurityException) { Diag.log("cannot change the call volume") }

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

    private suspend fun telegram(reach: Reach, text: String) = post(Telegram.url(reach.telegramToken, "sendMessage"), Telegram.message(reach.telegramChat, text))

    private suspend fun matrix(reach: Reach, text: String) = post(Matrix.sendUrl(reach.matrixUrl, reach.matrixRoom, java.util.UUID.randomUUID().toString()),
        Matrix.message(reach.matrixTo, text), Matrix.auth(reach.matrixToken), method = "PUT")

    private suspend fun whatsapp(reach: Reach, text: String) =
        if (reach.whatsappMeta) post(WhatsApp.metaUrl(reach.whatsappFrom), WhatsApp.metaMessage(reach.whatsappTo, reach.whatsappTemplate, text), Matrix.auth(reach.whatsappToken))
        else post(WhatsApp.callMeBotUrl(reach.whatsappTo, reach.whatsappKey, text), null, method = "GET", accepted = WhatsApp::accepted)

    private suspend fun ntfy(reach: Reach, text: String) =
        post(reach.ntfyUrl, text, mapOf("Priority" to "5", "Tags" to "baby", "Title" to "schlummerfunk"), "text/plain; charset=utf-8")

    /** https://github.com/bbernhard/signal-cli-rest-api. Signal itself offers nothing for apps. */
    private suspend fun signal(reach: Reach, to: List<String>, text: String) = post(reach.signalUrl.trimEnd('/') + "/v2/send",
        JsonObject(mapOf("message" to JsonPrimitive(text), "number" to JsonPrimitive(clean(reach.signalFrom)), "recipients" to buildJsonArray { to.forEach { add(JsonPrimitive(it)) } })).toString())

    private suspend fun post(url: String, body: String?, headers: Map<String, String> = emptyMap(), type: String = "application/json", method: String = "POST",
                             accepted: (Int, String) -> Boolean = { _, _ -> true }): Boolean {
        repeat(3) { attempt ->
            if (attempt > 0) delay(attempt * 4000L)
            val (code, answer) = withContext(Dispatchers.IO) { Http.request(url, body, headers, type, method) } ?: (null to "")
            Diag.log("notify: answer $code") // never the address: it may contain a key
            if (code != null && code in 200..299) return accepted(code, answer)
            if (code != null && code in 400..499 && code != 429) return false // wrong key or address, again will not help
        }
        return false
    }

    companion object {
        private const val CALL_MS = 5 * 60_000L
    }
}
