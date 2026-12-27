package monster.hexe.schlummerfunk.protocol

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val PROTOCOL_VERSION = 1
const val PROTOCOL_MIN_VERSION = 1

object Wire {
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = false; coerceInputValues = true }

    /** Null instead of an exception: the input comes from the network. */
    fun <T> decode(type: DeserializationStrategy<T>, text: String): T? = try {
        json.decodeFromString(type, text)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** The encrypted messages that set up a session. See PROTOCOL.md. */
@Serializable
data class Signal(
    val k: String = "",
    val v: Int = 0,
    val min: Int = 0,
    val sid: String = "",
    val to: String? = null,
    val n: Int = 0,
    val name: String? = null,
    /** Number of the offer; an answer repeats it, so that it cannot be taken for the answer to a newer offer. */
    val re: Int? = null,
    val sdp: String? = null,
    val cand: String? = null,
    val mid: String? = null,
    val mline: Int? = null,
    val pub: String? = null,
    /** Of a `bye`: [BY_USER] if somebody has ended the monitoring on purpose. */
    val why: String? = null,
    /** Of [SOUND]: what the `live` channel would carry. */
    val live: List<Live>? = null,
    /** Of [SOUND]: base64 of [OpusPackets]. */
    val opus: String? = null,
    /** Of [SOUND], instead of [opus]: the same with packets of [Adpcm]. */
    val adpcm: String? = null,
) {
    val compatible: Boolean get() = v >= PROTOCOL_MIN_VERSION && min <= PROTOCOL_VERSION

    companion object {
        const val HELLO = "hello"
        const val OFFER = "offer"
        const val ANSWER = "answer"
        const val CANDIDATE = "cand"
        const val RESTART = "restart"
        const val BYE = "bye"
        const val BY_USER = "user"
        /** Emergency path, see [BackupAsker]: the parent phone asks for sound, the baby phone sends it. */
        const val ASK = "ask"
        const val SOUND = "snd"
        const val PAIR_REQUEST = "pair-req"
        const val PAIR_OK = "pair-ok"
        const val PAIR_NO = "pair-no"
    }
}

/** Messages of the unreliable `live` channel. */
@Serializable
data class Live(
    val k: String = "",
    val n: Int = 0,
    val bat: Int? = null,
    val chg: Boolean? = null,
    val hot: Boolean? = null,
    val mic: String? = null,
    val video: Boolean? = null,
    val sound: Boolean? = null,
    val db: Float? = null,
    /** Of a level: [SoundKind.id] of the sound, missing while it is not recognised yet. */
    val snd: String? = null,
    /** Of a level: this is certainly not the baby. */
    val oth: Boolean? = null,
    /** Of a level: while a soothing sound plays, only something louder than this is the baby. */
    val flr: Float? = null,
    /** Of a heartbeat: the relay limits the picture to this many kbit/s. 0: it carries only sound at the moment. */
    val lim: Int? = null,
    /** Of a heartbeat: brightness of the night light in percent, and whether the screen can show it. */
    val lit: Int? = null,
    val vis: Boolean? = null,
) {
    companion object {
        const val HEARTBEAT = "hb"
        const val LEVEL = "lvl"
    }
}

/** Messages of the reliable `ctl` channel. */
@Serializable
data class Ctl(
    val k: String = "",
    val want: Want? = null,
    val on: Boolean? = null,
    val name: String? = null,
    val volume: Int? = null,
    val minutes: Int? = null,
    val videoAllowed: Boolean? = null,
    val hasFile: Boolean? = null,
    val relayKey: String? = null,
    /** Pictogram and [Blobs] id of the baby's photo. */
    val symbol: String? = null,
    val photo: String? = null,
    /** Sounds stored on the baby phone. Missing: it cannot store any. */
    val files: List<SoundFile>? = null,
    /** Id of a stored file. */
    val file: String? = null,
    val link: String? = null,
    /** Other apps on the baby phone can make a sound. */
    val loud: Boolean? = null,
    /** "Do not disturb" is on, but lets these through: some of [GAPS]. */
    val gaps: List<String>? = null,
    /** When an alarm clock on the baby phone rings, in Unix milliseconds. */
    val alarmAt: Long? = null,
    /** The screen of the baby phone can be a night light. */
    val light: Boolean? = null,
) {
    companion object {
        const val GAP_CALLS = "calls"
        const val GAP_CONTACTS = "contacts"
        const val GAP_FAVOURITES = "favourites"
        const val GAP_REPEATED = "repeated"
        const val GAP_MESSAGES = "messages"
        const val GAP_REMINDERS = "reminders"
        const val GAP_OTHER = "other"
        val GAPS = setOf(GAP_CALLS, GAP_CONTACTS, GAP_FAVOURITES, GAP_REPEATED, GAP_MESSAGES, GAP_REMINDERS, GAP_OTHER)

        const val WANT = "want"
        const val TALK = "talk"
        const val SOUND = "sound"
        /** Night light with the brightness [volume] in percent for so many [minutes]. */
        const val LIGHT = "light"
        const val CAPS = "caps"
        const val EVENT = "event"
        /** Send me the photo [file]. */
        const val GET = "get"
        /** Remove the sound [file]. */
        const val DELETE = "delete"
    }
}

@Serializable
data class SoundFile(val id: String, val name: String)

/** What one parent phone wants from the camera of the baby phone. */
@Serializable
data class Want(
    val video: Boolean = false,
    val motion: Boolean = false,
    val motionLevel: Int = 2,
    val torch: Boolean = false,
    val boost: Boolean = false,
    val camera: String = "back",
)

/** Messages between phone and server, and between phones on the LAN. */
@Serializable
data class Frame(
    val t: String = "",
    val v: Int? = null,
    val topic: String? = null,
    val role: String? = null,
    val data: String? = null,
    val relayKey: String? = null,
    val online: Boolean? = null,
    val code: String? = null,
    val servers: List<IceServer>? = null,
    val relay: Boolean? = null,
    val ttl: Int? = null,
    val others: List<String>? = null,
    /** What each phone may send through a relay that is open for everybody, in kbit/s. 0: only sound. Missing: no limit. */
    val video: Int? = null,
) {
    fun encode(): String = Wire.json.encodeToString(serializer(), this)

    companion object {
        fun decode(text: String): Frame? = Wire.decode(serializer(), text)
    }
}

@Serializable
data class IceServer(val urls: List<String> = emptyList(), val username: String? = null, val credential: String? = null)

/** Numbers outgoing signals of one session. */
class SignalSequence {
    private var next = 0

    @Synchronized
    fun number(signal: Signal): Signal = signal.copy(n = ++next)
}

/** Signals can arrive twice, through LAN and server. True for the first copy only. */
class SignalFilter {
    private val seen = LinkedHashSet<String>()

    @Synchronized
    fun isNew(signal: Signal): Boolean {
        if (!seen.add(signal.sid + "/" + signal.n)) return false
        if (seen.size > 2000) seen.remove(seen.first())
        return true
    }
}
