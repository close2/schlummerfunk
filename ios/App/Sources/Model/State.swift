import Foundation

let DEFAULT_SERVER = "wss://schlummerfunk.hexe.monster"

enum Playback: String, Codable, CaseIterable { case continuous, noise, alerts }

/** Ways to reach somebody without a paired phone. An iPhone lets no app call or send SMS by itself. */
enum Channel: String, Codable, CaseIterable { case telegram, ntfy, signal, matrix, whatsapp }

/** Who is written to if nobody has reacted, or if there is no parent phone at all. */
struct Reach: Codable, Equatable {
    var on = true
    var telegramToken = ""
    var telegramChat = ""
    var telegramName = ""
    var ntfyUrl = ""
    var signalUrl = ""
    var signalFrom = ""
    /** Phone numbers. */
    var signalTo: [String] = []
    var matrixUrl = ""
    var matrixToken = ""
    /** The room with [matrixTo], who gets the messages. */
    var matrixRoom = ""
    var matrixTo = ""
    /** The key was made for this app, so it can be destroyed. */
    var matrixLogin = false
    var whatsappTo = ""
    /** Through Meta's interface for companies instead of CallMeBot. */
    var whatsappMeta = false
    var whatsappKey = ""
    var whatsappFrom = ""
    var whatsappToken = ""
    var whatsappTemplate = ""
    /** Parent phone: the alarm rings that long before. Baby phone: that long without a parent phone. */
    var delayMinutes = 3
    var repeatMinutes = 5

    var telegram: Bool { !telegramToken.isEmpty && !telegramChat.isEmpty }
    var signal: Bool { !signalUrl.isEmpty && signalTo.contains(where: isPhoneNumber) }
    var whatsapp: Bool {
        !whatsappTo.isEmpty && (whatsappMeta ? !whatsappFrom.isEmpty && !whatsappToken.isEmpty && !whatsappTemplate.isEmpty : !whatsappKey.isEmpty)
    }
    var ready: Bool { on && (telegram || !ntfyUrl.isEmpty || !matrixRoom.isEmpty || signal || whatsapp) }
}

/** Where a smart home is told what happens. This phone only sends and takes no orders. */
struct Home: Codable, Equatable {
    var on = false
    var webhook = ""
    /** See Broker.parse. */
    var broker = ""
    var user = ""
    var password = ""
}

struct Settings: Codable, Equatable {
    var deviceName = ""
    var server = DEFAULT_SERVER
    var relayKey = ""
    // Parent phone
    var playback = Playback.continuous
    var sensitivity = 50
    var gainPercent = 100
    /** Noise that is certainly not the baby neither switches on the sound nor rings. */
    var filterOthers = false
    var noiseAlert = false
    /** Quiet noises have to last longer before it rings. */
    var quietLater = false
    /** The night screen becomes slowly brighter when the baby is heard. */
    var brighten = false
    var warnSeconds = 10
    var alarmSeconds = 30
    /** A message of the system if the app stops working. */
    var watchdog = true
    var forceSpeaker = true
    /** Percent of the loudest tone this app can make. */
    var alarmVolume = 40
    // Baby phone
    var allowVideo = true
    var babyName = ""
    var babySymbol = ""
    /** Id of the picture among the stored files. */
    var babyPhoto = ""
    // Both
    var nightScreen = true
    var reach = Reach()
    var home = Home()
}

/** backup: only sound, through the server or the local network, because WebRTC does not get through. */
enum Route: String, Codable { case none, local, direct, relay, backup }

struct PairInfo: Equatable, Identifiable {
    var id: String
    var name: String
    var role: Role
    var server: String
    var hasRelayKey: Bool
    var want: Want
    var symbol = ""
    var photo = ""
    var viewer = false
}

/** One noise in the child's room. [kind]: SoundKind.id. Times are wall clock. */
struct Heard: Equatable {
    var from: Int64
    var to: Int64
    var kind: String
    var filtered: Bool
}

/** What the parent phone knows about one baby phone. */
struct BabyState: Equatable, Identifiable {
    var id: String
    var name: String
    var health = LinkHealth.waiting
    var secondsSilent = 0
    /** While it is silent: whose network has failed. */
    var fault = Fault.unknown
    var route = Route.none
    var level: Float = SILENCE_DB
    var noisy = false
    /** Since when the baby was not heard, and when there was any noise at all. Wall clock, 0: unknown. */
    var quietSince: Int64 = 0
    var lastNoise: Int64 = 0
    var sounds: [Heard] = []
    var battery: Int?
    var charging: Bool?
    var micOk = true
    var stopped = false
    var outdated = false
    var videoAllowed = false
    var videoOn = false
    /** Changes whenever the picture comes from another connection. */
    var videoEpoch = 0
    /** In kbit/s, set by a busy relay. 0: only sound. */
    var videoLimit: Int?
    var soundOn = false
    var hasSoundFile = false
    /** Nil: this baby phone cannot store sounds. */
    var files: [SoundFile]?
    var soundFailed = false
    /** Percent of a file on its way to the baby phone, -1: it did not arrive. */
    var sending: Int?
    var symbol = ""
    var photo = ""
    /** Something on the baby phone can wake the child. */
    var loud = false
    var gaps: [String] = []
    var alarmAt: Int64 = 0
    var talking = false
    /** The picture is wanted, but for so many seconds nothing new has arrived. */
    var pictureAge = 0
    /** Noise alerts wait until the baby sleeps, at the latest until then. Wall clock, 0: they do not. */
    var pausedLatest: Int64 = 0
    /** Night light of the baby phone in percent. Nil: it has none. */
    var light: Int?
    /** Its screen is off or shows something else. */
    var lightHidden = false
    /** Noise that is reason enough for an alert. */
    var crying = false
    /** When something has moved. Wall clock. */
    var movedAt: Int64 = 0
}

/** What the baby phone knows about one parent phone, or about a browser ([viewer]), which never replaces a parent phone. */
struct ListenerState: Equatable, Identifiable {
    var id: String
    var name: String
    var route: Route
    var watching: Bool
    var talking: Bool
    var viewer = false
}

enum PairingPhase { case showCode, confirm, searching, waitConfirm, done, refused, expired, invalid, outdated, full }

struct PairingState: Equatable {
    var phase: PairingPhase
    var code = ""
    var peerName = ""
    /** Both phones must show the same digits. */
    var compare = ""
}

struct UiState: Equatable {
    var role: Role?
    var running = false
    var settings = Settings()
    var pairs: [PairInfo] = []
    var babies: [BabyState] = []
    var listeners: [ListenerState] = []
    var pairing: PairingState?
    var problems: [Ringing] = []
    var ringing = false
    /** Parent phone: name of headphones or the like that get the sound. */
    var output: String?
    var micLevel: Float?
    var micOk = true
    var serverConnected: Bool?
    var relayAvailable = false
    var relayPaused = false
    var relayKeyRejected = false
    var relayMissing = false
    var cameraOn = false
    var soundOn = false
    var hot = false
    /** Baby phone: no parent phone is there, so it writes by itself. */
    var alone = false
    /** Baby phone: brightness of the night light in percent. */
    var light = 0
    var noisy = false
    var movedAt: Int64 = 0
    var battery: Int?
    var charging: Bool?
    /** What the smart home says. Nil: not set up. */
    var homeBroker: Mqtt.State?
    var homeWebhook: Bool?
    /** Latest result of every way to reach somebody. */
    var reached: [Channel: Bool] = [:]
    /** The system has ended the app while it was watching. */
    var interrupted = false
}

enum LogKind: String, Codable {
    case started, stopped, connected, lost, restored, noise, motion, micFailed, babyBattery, parentBattery, unplugged, hot, watchdog, listening, left,
         watching, videoOff, talk, paired, sound, notified, notifyFailed, soundFailed, paused, pauseOver, light
}

struct LogEntry: Codable, Equatable, Identifiable {
    var time: Int64
    var kind: LogKind
    var who = ""
    var detail = ""
    var id: String { "\(time)\(kind.rawValue)\(who)" }
}

struct StoredPair: Codable, Equatable {
    var id: String
    var name: String
    /** The role of this phone in the pair. */
    var role: Role
    var key: String
    var server: String
    var relayKey = ""
    var lan: [String] = []
    var want = Want()
    /** Survives a restart of the app during the night. */
    var quietSince: Int64 = 0
    var symbol = ""
    var photo = ""
    /** Name and picture were chosen on this phone, so those of the baby phone do not replace them. */
    var ownProfile = false
    /** Baby phone: the other side is a browser that may only watch. */
    var viewer = false
}

extension StoredPair {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        name = c.get(.name) ?? "?"
        role = try c.decode(Role.self, forKey: .role)
        key = try c.decode(String.self, forKey: .key)
        server = c.get(.server) ?? ""
        relayKey = c.get(.relayKey) ?? ""
        lan = c.get(.lan) ?? []
        want = c.get(.want) ?? Want()
        quietSince = c.get(.quietSince) ?? 0
        symbol = c.get(.symbol) ?? ""
        photo = c.get(.photo) ?? ""
        ownProfile = c.get(.ownProfile) ?? false
        viewer = c.get(.viewer) ?? false
    }
}

struct Stored: Codable, Equatable {
    var role: Role?
    /** True while monitoring, so that a restart after a crash can be noticed. */
    var running = false
    var settings = Settings()
    var pairs: [StoredPair] = []
    var lanPort = 0
    /** Server address to the other servers of the same operator. */
    var otherServers: [String: [String]] = [:]
    /** Baby phone: sounds that parents have sent. */
    var files: [SoundFile] = []
    /** Random name of this phone for a smart home. */
    var homeId = ""
}
