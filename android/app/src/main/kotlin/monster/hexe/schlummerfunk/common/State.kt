package monster.hexe.schlummerfunk.common

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import monster.hexe.schlummerfunk.protocol.AlarmReason
import monster.hexe.schlummerfunk.protocol.Fault
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.Mqtt
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.SoundFile
import monster.hexe.schlummerfunk.protocol.Want

const val DEFAULT_SERVER = "wss://schlummerfunk.hexe.monster"

/** Used between the two processes and for storage. */
val AppJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }

@Serializable
enum class Playback { CONTINUOUS, NOISE, ALERTS }

enum class Channel { CALL, SMS, TELEGRAM, NTFY, SIGNAL, MATRIX, WHATSAPP }

@Serializable
data class Contact(val name: String, val number: String, val call: Boolean = true, val sms: Boolean = false, val signal: Boolean = false)

/** Who is called or written to if nobody has reacted, or if there is no parent phone at all. */
@Serializable
data class Reach(
    val on: Boolean = true,
    /** Called one after the other. */
    val contacts: List<Contact> = emptyList(),
    val telegramToken: String = "",
    val telegramChat: String = "",
    val telegramName: String = "",
    val ntfyUrl: String = "",
    val signalUrl: String = "",
    val signalFrom: String = "",
    val matrixUrl: String = "",
    val matrixToken: String = "",
    /** The room with [matrixTo], who gets the messages. */
    val matrixRoom: String = "",
    val matrixTo: String = "",
    /** The key was made for this app, so it can be destroyed. */
    val matrixLogin: Boolean = false,
    val whatsappTo: String = "",
    /** Through Meta's interface for companies instead of CallMeBot. */
    val whatsappMeta: Boolean = false,
    /** For CallMeBot. */
    val whatsappKey: String = "",
    // For Meta: id of the sending number, access token, and "name:language" of the template.
    val whatsappFrom: String = "",
    val whatsappToken: String = "",
    val whatsappTemplate: String = "",
    /** Parent phone: the alarm rings that long before. Baby phone: that long without a parent phone. */
    val delayMinutes: Int = 3,
    val repeatMinutes: Int = 5,
) {
    val calls get() = contacts.any { it.call }
    val texts get() = contacts.any { it.sms }
    val telegram get() = telegramToken.isNotEmpty() && telegramChat.isNotEmpty()
    val signal get() = signalUrl.isNotEmpty() && contacts.any { it.signal }
    val whatsapp get() = whatsappTo.isNotEmpty() &&
        if (whatsappMeta) whatsappFrom.isNotEmpty() && whatsappToken.isNotEmpty() && whatsappTemplate.isNotEmpty() else whatsappKey.isNotEmpty()
    val ready get() = on && (calls || texts || telegram || ntfyUrl.isNotEmpty() || matrixRoom.isNotEmpty() || signal || whatsapp)
}

/** Where a smart home is told what happens. This phone only sends and takes no orders. */
@Serializable
data class Home(
    val on: Boolean = false,
    val webhook: String = "",
    /** See Broker.parse. */
    val broker: String = "",
    val user: String = "",
    val password: String = "",
)

@Serializable
data class Settings(
    val deviceName: String = "",
    val server: String = DEFAULT_SERVER,
    val relayKey: String = "",
    // Parent phone
    val playback: Playback = Playback.CONTINUOUS,
    val sensitivity: Int = 50,
    val gainPercent: Int = 100,
    /** Noise that is certainly not the baby neither switches on the sound nor rings. */
    val filterOthers: Boolean = false,
    val noiseAlert: Boolean = false,
    /** Quiet noises have to last longer before it rings. */
    val quietLater: Boolean = false,
    /** The night screen becomes slowly brighter when the baby is heard. */
    val brighten: Boolean = false,
    val warnSeconds: Int = 10,
    val alarmSeconds: Int = 30,
    val watchdog: Boolean = true,
    val forceSpeaker: Boolean = true,
    /** Percent of the loudest possible alarm, no matter how loud the alarm clock is set. */
    val alarmVolume: Int = 40,
    // Baby phone
    val allowVideo: Boolean = true,
    val soundFile: String = "",
    val soundFileName: String = "",
    /** Other apps make no sound while this phone watches. Needs a permission of Android. */
    val quietPhone: Boolean = true,
    val babyName: String = "",
    val babySymbol: String = "",
    /** Id of the picture among the stored files. */
    val babyPhoto: String = "",
    // Both
    val nightScreen: Boolean = true,
    val forceWifi: Boolean = false,
    val openPorts: Boolean = false,
    val checkUpdates: Boolean = true,
    val reach: Reach = Reach(),
    val home: Home = Home(),
)

@Serializable
enum class Route { NONE, LOCAL, DIRECT, RELAY,
    /** Only sound, through the server or the local network, because WebRTC does not get through. */
    BACKUP }

@Serializable
data class PairInfo(val id: String, val name: String, val role: Role, val server: String, val hasRelayKey: Boolean, val want: Want,
    val symbol: String = "", val photo: String = "", val viewer: Boolean = false)

/** One noise in the child's room. [kind]: SoundKind.id. Times are wall clock. */
@Serializable
data class Heard(val from: Long, val to: Long, val kind: String, val filtered: Boolean)

/** What the parent phone knows about one baby phone. */
@Serializable
data class BabyState(
    val id: String,
    val name: String,
    val health: LinkHealth = LinkHealth.WAITING,
    val secondsSilent: Int = 0,
    /** While it is silent: whose network has failed. */
    val fault: Fault = Fault.UNKNOWN,
    val route: Route = Route.NONE,
    val level: Float = -96f,
    val noisy: Boolean = false,
    /** Since when the baby was not heard, and when there was any noise at all. Wall clock, 0: unknown. */
    val quietSince: Long = 0,
    val lastNoise: Long = 0,
    val sounds: List<Heard> = emptyList(),
    val battery: Int? = null,
    val charging: Boolean? = null,
    val micOk: Boolean = true,
    val stopped: Boolean = false,
    val outdated: Boolean = false,
    val videoAllowed: Boolean = false,
    val videoOn: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    /** In kbit/s, set by a busy relay. 0: only sound. */
    val videoLimit: Int? = null,
    val soundOn: Boolean = false,
    val hasSoundFile: Boolean = false,
    /** Null: this baby phone cannot store sounds. */
    val files: List<SoundFile>? = null,
    /** The last sound could not be played. */
    val soundFailed: Boolean = false,
    /** Percent of a file on its way to the baby phone, -1: it did not arrive. */
    val sending: Int? = null,
    val symbol: String = "",
    val photo: String = "",
    /** Something on the baby phone can wake the child: other apps, or an alarm clock at this time. */
    val loud: Boolean = false,
    /** Its "do not disturb" is on, but lets these through. */
    val gaps: List<String> = emptyList(),
    val alarmAt: Long = 0,
    val talking: Boolean = false,
    /** The picture is wanted, but for so many seconds nothing new has arrived. */
    val pictureAge: Int = 0,
    /** Noise alerts wait until the baby sleeps: until then if it stays quiet, and at the latest. Wall clock, 0: they do not. */
    val pausedUntil: Long = 0,
    val pausedLatest: Long = 0,
    /** Night light of the baby phone in percent. Null: it has none. */
    val light: Int? = null,
    /** Its screen is off or shows something else. */
    val lightHidden: Boolean = false,
    /** Noise that is reason enough for an alert. */
    val crying: Boolean = false,
    /** When something has moved. Wall clock. */
    val movedAt: Long = 0,
)

/** What the baby phone knows about one parent phone, or about a browser ([viewer]), which never replaces a parent phone. */
@Serializable
data class ListenerState(val id: String, val name: String, val route: Route, val watching: Boolean, val talking: Boolean, val viewer: Boolean = false)

@Serializable
enum class PairingPhase { SHOW_CODE, CONFIRM, SEARCHING, WAIT_CONFIRM, DONE, REFUSED, EXPIRED, INVALID, OUTDATED, FULL }

@Serializable
data class PairingState(val phase: PairingPhase, val code: String = "", val peerName: String = "",
    /** Both phones must show the same digits. */
    val compare: String = "")

@Serializable
data class Ringing(val source: String, val reason: AlarmReason)

@Serializable
data class UiState(
    val loaded: Boolean = false,
    val role: Role? = null,
    val running: Boolean = false,
    val settings: Settings = Settings(),
    val pairs: List<PairInfo> = emptyList(),
    val babies: List<BabyState> = emptyList(),
    val listeners: List<ListenerState> = emptyList(),
    val pairing: PairingState? = null,
    val problems: List<Ringing> = emptyList(),
    val ringing: Boolean = false,
    /** Parent phone: name of headphones or the like that get the sound. */
    val output: String? = null,
    val micLevel: Float? = null,
    val micOk: Boolean = true,
    val serverConnected: Boolean? = null,
    val relayAvailable: Boolean = false,
    /** The relay for everybody has nothing left at the moment. */
    val relayPaused: Boolean = false,
    val relayKeyRejected: Boolean = false,
    /** There is a key, but the server has no relay. */
    val relayMissing: Boolean = false,
    val cameraOn: Boolean = false,
    val soundOn: Boolean = false,
    val hot: Boolean = false,
    /** Baby phone: no parent phone is there, so it calls or writes by itself. */
    val alone: Boolean = false,
    /** Baby phone: brightness of the night light in percent. */
    val light: Int = 0,
    val noisy: Boolean = false,
    val movedAt: Long = 0,
    val battery: Int? = null,
    val charging: Boolean? = null,
    /** What the smart home says. Null: not set up. */
    val homeBroker: Mqtt.State? = null,
    val homeWebhook: Boolean? = null,
    /** Latest result of every way to reach somebody. */
    val reached: Map<Channel, Boolean> = emptyMap(),
)

@Serializable
sealed interface Command {
    @Serializable data class SetRole(val role: Role?) : Command
    @Serializable data object Stop : Command
    /** Somebody looks at the app. */
    @Serializable data object Opened : Command
    @Serializable data object Silence : Command
    @Serializable data class Save(val settings: Settings) : Command
    @Serializable data object CreateInvite : Command
    @Serializable data class AnswerPairing(val accept: Boolean) : Command
    @Serializable data class JoinInvite(val code: String) : Command
    @Serializable data object EndPairing : Command
    @Serializable data class RemovePair(val id: String) : Command
    @Serializable data class RenamePair(val id: String, val name: String) : Command
    @Serializable data class SetWant(val id: String, val want: Want) : Command
    @Serializable data class Talk(val id: String, val on: Boolean) : Command
    @Serializable data class Sound(val id: String, val on: Boolean, val name: String, val volume: Int, val minutes: Int,
        val file: String = "", val link: String = "") : Command
    @Serializable data class SendFile(val id: String, val uri: String, val name: String) : Command
    @Serializable data class DeleteFile(val id: String, val file: String) : Command
    /** [id] null: the own baby of this baby phone, told to all parent phones. */
    @Serializable data class SetProfile(val id: String?, val name: String, val symbol: String, val photo: String) : Command
    @Serializable data class TestReach(val channel: Channel) : Command
    @Serializable data class TestAlarm(val on: Boolean) : Command
    /** No noise alerts until the baby sleeps. */
    @Serializable data class Pause(val id: String, val on: Boolean) : Command
    /** [percent] 0: off. [minutes] 0: until it is switched off. */
    @Serializable data class Light(val id: String, val percent: Int, val minutes: Int) : Command
    /** The user interface is on the screen, or no longer. */
    @Serializable data class Visible(val on: Boolean) : Command
    @Serializable data object TestHome : Command
}

@Serializable
enum class LogKind { STARTED, STOPPED, CONNECTED, LOST, RESTORED, NOISE, MOTION, MIC_FAILED, BABY_BATTERY, PARENT_BATTERY, UNPLUGGED, HOT, WATCHDOG, LISTENING, LEFT, WATCHING, VIDEO_OFF, TALK, PAIRED, SOUND, NOTIFIED, NOTIFY_FAILED, SOUND_FAILED, PAUSED, PAUSE_OVER, LIGHT }

@Serializable
data class LogEntry(val time: Long, val kind: LogKind, val who: String = "", val detail: String = "")
