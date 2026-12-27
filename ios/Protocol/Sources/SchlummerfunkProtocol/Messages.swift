import Foundation

let PROTOCOL_VERSION = 1
let PROTOCOL_MIN_VERSION = 1

enum Wire {
    static func encode<T: Encodable>(_ value: T) -> String {
        let e = JSONEncoder()
        e.outputFormatting = [.withoutEscapingSlashes]
        guard let data = try? e.encode(value) else { return "{}" }
        return String(decoding: data, as: UTF8.self)
    }

    /** Nil instead of an error: the input comes from the network. */
    static func decode<T: Decodable>(_ type: T.Type, _ text: String) -> T? {
        try? JSONDecoder().decode(type, from: Data(text.utf8))
    }
}

extension KeyedDecodingContainer {
    /** Missing, null and of another type are all the same: not there. */
    func get<T: Decodable>(_ key: Key) -> T? { (try? decodeIfPresent(T.self, forKey: key)) ?? nil }
}

/** The encrypted messages that set up a session. See PROTOCOL.md. */
struct Signal: Codable, Equatable {
    var k = ""
    var v = 0
    var min = 0
    var sid = ""
    var to: String?
    var n = 0
    var name: String?
    /** Number of the offer; an answer repeats it, so that it cannot be taken for the answer to a newer offer. */
    var re: Int?
    var sdp: String?
    var cand: String?
    var mid: String?
    var mline: Int?
    var pub: String?
    /** Of a `bye`: `byUser` if somebody has ended the monitoring on purpose. */
    var why: String?
    /** Of `sound`: what the `live` channel would carry. */
    var live: [Live]?
    /** Of `sound`: base64 of `OpusPackets`. */
    var opus: String?
    /** Of `sound`, instead of `opus`: the same with packets of `Adpcm`. */
    var adpcm: String?

    var compatible: Bool { v >= PROTOCOL_MIN_VERSION && min <= PROTOCOL_VERSION }

    static let hello = "hello", offer = "offer", answer = "answer", candidate = "cand", restart = "restart", bye = "bye"
    static let byUser = "user"
    /** Emergency path, see `BackupAsker`: the parent phone asks for sound, the baby phone sends it. */
    static let ask = "ask", sound = "snd"
    static let pairRequest = "pair-req", pairOk = "pair-ok", pairNo = "pair-no"

    /** A signal of the current protocol version. */
    static func make(_ kind: String, sid: String, to: String?) -> Signal {
        Signal(k: kind, v: PROTOCOL_VERSION, min: PROTOCOL_MIN_VERSION, sid: sid, to: to)
    }
}

extension Signal {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(k: c.get(.k) ?? "", v: c.get(.v) ?? 0, min: c.get(.min) ?? 0, sid: c.get(.sid) ?? "", to: c.get(.to), n: c.get(.n) ?? 0,
            name: c.get(.name), re: c.get(.re), sdp: c.get(.sdp), cand: c.get(.cand), mid: c.get(.mid), mline: c.get(.mline),
            pub: c.get(.pub), why: c.get(.why), live: c.get(.live), opus: c.get(.opus), adpcm: c.get(.adpcm))
    }
}

/** Messages of the unreliable `live` channel. */
struct Live: Codable, Equatable {
    var k = ""
    var n = 0
    var bat: Int?
    var chg: Bool?
    var hot: Bool?
    var mic: String?
    var video: Bool?
    var sound: Bool?
    var db: Float?
    /** Of a level: `SoundKind.id` of the sound, missing while it is not recognised yet. */
    var snd: String?
    /** Of a level: this is certainly not the baby. */
    var oth: Bool?
    /** Of a level: while a soothing sound plays, only something louder than this is the baby. */
    var flr: Float?
    /** Of a heartbeat: the relay limits the picture to this many kbit/s. 0: it carries only sound at the moment. */
    var lim: Int?
    /** Of a heartbeat: brightness of the night light in percent, and whether the screen can show it. */
    var lit: Int?
    var vis: Bool?

    static let heartbeat = "hb", level = "lvl"
}

extension Live {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(k: c.get(.k) ?? "", n: c.get(.n) ?? 0, bat: c.get(.bat), chg: c.get(.chg), hot: c.get(.hot), mic: c.get(.mic),
            video: c.get(.video), sound: c.get(.sound), db: c.get(.db), snd: c.get(.snd), oth: c.get(.oth), flr: c.get(.flr), lim: c.get(.lim),
            lit: c.get(.lit), vis: c.get(.vis))
    }
}

struct SoundFile: Codable, Equatable, Hashable, Identifiable {
    var id: String
    var name: String
}

/** What one parent phone wants from the camera of the baby phone. */
struct Want: Codable, Equatable {
    var video = false
    var motion = false
    var motionLevel = 2
    var torch = false
    var boost = false
    var camera = "back"
}

extension Want {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(video: c.get(.video) ?? false, motion: c.get(.motion) ?? false, motionLevel: c.get(.motionLevel) ?? 2,
            torch: c.get(.torch) ?? false, boost: c.get(.boost) ?? false, camera: c.get(.camera) ?? "back")
    }
}

/** Messages of the reliable `ctl` channel. */
struct Ctl: Codable, Equatable {
    var k = ""
    var want: Want?
    var on: Bool?
    var name: String?
    var volume: Int?
    var minutes: Int?
    var videoAllowed: Bool?
    var hasFile: Bool?
    var relayKey: String?
    /** Pictogram and `Blobs` id of the baby's photo. */
    var symbol: String?
    var photo: String?
    /** Sounds stored on the baby phone. Missing: it cannot store any. */
    var files: [SoundFile]?
    /** Id of a stored file. */
    var file: String?
    var link: String?
    /** Other apps on the baby phone can make a sound. */
    var loud: Bool?
    /** "Do not disturb" is on, but lets these through: some of `gaps`. */
    var gaps: [String]?
    /** When an alarm clock on the baby phone rings, in Unix milliseconds. */
    var alarmAt: Int64?
    /** The screen of the baby phone can be a night light. */
    var light: Bool?

    static let gapCalls = "calls", gapContacts = "contacts", gapFavourites = "favourites", gapRepeated = "repeated"
    static let gapMessages = "messages", gapReminders = "reminders", gapOther = "other"
    static let allGaps: Set<String> = [gapCalls, gapContacts, gapFavourites, gapRepeated, gapMessages, gapReminders, gapOther]

    static let want = "want", talk = "talk", sound = "sound", caps = "caps", event = "event"
    /** Night light with the brightness `volume` in percent for so many `minutes`. */
    static let light = "light"
    /** Send me the photo `file`. */
    static let get = "get"
    /** Remove the sound `file`. */
    static let delete = "delete"
}

extension Ctl {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(k: c.get(.k) ?? "", want: c.get(.want), on: c.get(.on), name: c.get(.name), volume: c.get(.volume), minutes: c.get(.minutes),
            videoAllowed: c.get(.videoAllowed), hasFile: c.get(.hasFile), relayKey: c.get(.relayKey), symbol: c.get(.symbol), photo: c.get(.photo),
            files: c.get(.files), file: c.get(.file), link: c.get(.link), loud: c.get(.loud), gaps: c.get(.gaps), alarmAt: c.get(.alarmAt),
            light: c.get(.light))
    }
}

struct IceServer: Codable, Equatable, Hashable {
    var urls: [String] = []
    var username: String?
    var credential: String?
}

extension IceServer {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(urls: c.get(.urls) ?? [], username: c.get(.username), credential: c.get(.credential))
    }
}

/** Messages between phone and server, and between phones on the LAN. */
struct Frame: Codable, Equatable {
    var t = ""
    var v: Int?
    var topic: String?
    var role: String?
    var data: String?
    var relayKey: String?
    var online: Bool?
    var code: String?
    var servers: [IceServer]?
    var relay: Bool?
    var ttl: Int?
    var others: [String]?
    /** What each phone may send through a relay that is open for everybody, in kbit/s. 0: only sound. Missing: no limit. */
    var video: Int?

    func encode() -> String { Wire.encode(self) }
    static func decode(_ text: String) -> Frame? { Wire.decode(Frame.self, text) }
}

extension Frame {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(t: c.get(.t) ?? "", v: c.get(.v), topic: c.get(.topic), role: c.get(.role), data: c.get(.data), relayKey: c.get(.relayKey),
            online: c.get(.online), code: c.get(.code), servers: c.get(.servers), relay: c.get(.relay), ttl: c.get(.ttl), others: c.get(.others),
            video: c.get(.video))
    }
}

/** Numbers outgoing signals of one session. */
final class SignalSequence {
    private var next = 0
    private let lock = NSLock()

    func number(_ signal: Signal) -> Signal {
        lock.lock(); defer { lock.unlock() }
        next += 1
        var s = signal
        s.n = next
        return s
    }
}

/** Signals can arrive twice, through LAN and server. True for the first copy only. */
final class SignalFilter {
    private var seen = Set<String>()
    private var order: [String] = []
    private let lock = NSLock()

    func isNew(_ signal: Signal) -> Bool {
        lock.lock(); defer { lock.unlock() }
        let key = signal.sid + "/" + String(signal.n)
        if !seen.insert(key).inserted { return false }
        order.append(key)
        if order.count > 2000 { seen.remove(order.removeFirst()) }
        return true
    }
}

/** Milliseconds that only go forward, also while the phone sleeps. */
func monotonicMs() -> Int64 {
    var t = timespec()
    clock_gettime(CLOCK_MONOTONIC, &t)
    return Int64(t.tv_sec) * 1000 + Int64(t.tv_nsec) / 1_000_000
}

func wallClockMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
