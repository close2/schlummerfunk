import Foundation

/**
 * The emergency path of the parent phone: if WebRTC does not get through, the baby phone sends sound and heartbeat in the same
 * encrypted envelopes as the signals, through LAN and servers. About a second late, no picture, no talking.
 * Pure logic, not thread safe. See PROTOCOL.md.
 */
final class BackupAsker {
    static let askPause: Int64 = 2_000
    static let freshMs: Int64 = 8_000
    static let levelPause: Int64 = 250

    private var sid = ""
    /** Id of the baby phone's answers. It sends sound only to somebody who knows it: an old request that was recorded does not. */
    private var peer: String?
    private var n = 0
    private var nextAsk: Int64 = 0
    private var lastIn = 0
    private var asked: [(n: Int, at: Int64)] = []
    private var levelAt: Int64 = 0
    private(set) var active = false

    func start(_ now: Int64) {
        if active { return }
        active = true
        sid = Crypto.randomId()
        peer = nil
        n = 0
        lastIn = 0
        nextAsk = now
        asked = []
    }

    func stop() { active = false }

    /** What has to be sent now, if anything. */
    func tick(_ now: Int64) -> Signal? {
        if !active || now < nextAsk { return nil }
        nextAsk = now + BackupAsker.askPause
        n += 1
        asked.append((n, now))
        asked.removeAll { now - $0.at > BackupAsker.freshMs }
        var s = Signal.make(Signal.ask, sid: sid, to: peer)
        s.n = n
        s.re = lastIn
        return s
    }

    /**
     * True if this is new and was sent just now: it names one of the latest requests. So nobody can play an old quiet night to the
     * parents, and a connection that delivers late does not count as one.
     */
    func accepts(_ now: Int64, _ signal: Signal) -> Bool {
        guard active, signal.to == sid, asked.contains(where: { $0.n == signal.re && now - $0.at <= BackupAsker.freshMs }) else { return false }
        if signal.sid != peer { // the first answer, or the baby phone has started again
            peer = signal.sid
            lastIn = 0
            nextAsk = now
        }
        if signal.n <= lastIn { return false } // through LAN and server
        lastIn = signal.n
        return true
    }

    /** When each of the `count` level reports of a message was measured. They arrive together, but came one after the other. */
    func levelTimes(_ now: Int64, count: Int) -> [Int64] {
        (0..<count).map { i in
            let ideal = now - Int64(count - 1 - i) * BackupAsker.levelPause
            let next = levelAt + BackupAsker.levelPause
            levelAt = abs(next - ideal) < 1000 ? next : max(ideal, levelAt)
            return levelAt
        }
    }
}

/**
 * When the parent phone needs the emergency path. It begins without sound over WebRTC, and ends only after WebRTC has worked steadily:
 * in a bad network single packets get through now and then, and must not switch off the path that works.
 */
final class BackupSwitch {
    /** Both are noticed every two seconds, so one may be missing. */
    static let longestGap: Int64 = 4_500
    static let steadyMs: Int64 = 8_000

    private let startedAt: Int64
    private var on = false
    private var steadySince: Int64

    init(startedAt: Int64) {
        self.startedAt = startedAt
        steadySince = startedAt
    }

    /** `heard`: last sound and heartbeat over WebRTC, 0 if there was nothing. */
    func needed(_ now: Int64, heard: Int64) -> Bool {
        if heard <= 0 || now - heard >= BackupSwitch.longestGap { steadySince = now }
        on = on ? now - steadySince < BackupSwitch.steadyMs : now - max(heard, startedAt) >= ParentLink.aliveMs
        return on
    }
}

/** One way to play sound. It has to prove all the time that it plays. Other ways do not count: they may work while this one is dead. */
final class PlayWatch {
    private static let restartPause: Int64 = 30_000

    private var expectedSince: Int64 = 0
    private var expectedAt: Int64 = 0
    private var failedAt: Int64 = 0
    private var restartedAt = -PlayWatch.restartPause

    init() {}

    /** True if it has to be started again now. */
    func restart(_ now: Int64, expected: Bool, playedAt: Int64) -> Bool {
        if !expected {
            expectedSince = now
            // Long enough for a new connection after the repair. Without one there is nothing to play.
            if now - expectedAt > 40_000 { failedAt = 0 }
        } else { expectedAt = now }
        if playedAt > failedAt && now - playedAt < 1000 { failedAt = 0 }
        if now - max(playedAt, expectedSince) <= 5_000 { return false }
        if failedAt == 0 { failedAt = now }
        if now - restartedAt < PlayWatch.restartPause { return false }
        restartedAt = now
        return true
    }

    func failed(_ now: Int64) -> Bool { failedAt != 0 && now - failedAt > 10_000 }
}

/** The baby phone's side of the emergency path for one parent phone. */
final class BackupSender {
    enum Reply { case none, greeting, sound }

    static let patience: Int64 = 8_000
    static let greetingPause: Int64 = 500

    private var sid = Crypto.randomId()
    private var peer = ""
    private var lastAsk = 0
    private var n = 0
    private var until: Int64 = 0
    private var greetedAt = -BackupSender.greetingPause
    /** Ids of earlier interruptions. A parent phone never uses one again, but somebody may have recorded its requests. */
    private var over = Set<String>()
    private static let mostIds = 100
    private static let lag: Int64 = 2_000
    private static let lagOver: Int64 = 1_000
    /** Requests come every two seconds, so some are always on the way. */
    private static let mostWaiting = 5

    /** What the parent phone has not confirmed yet. */
    private var sent: [(n: Int, at: Int64, sound: Bool)] = []
    /** The connection is too slow. Everything would arrive later and later, until it is too old to count. */
    private var lagging = false

    func active(_ now: Int64) -> Bool { now < until }

    /** What the request deserves: nothing, one message that only tells our id, or sound for the next seconds. */
    func onAsk(_ now: Int64, _ signal: Signal) -> Reply {
        if (!active(now) && until > 0) || over.count >= BackupSender.mostIds { // old requests that somebody has recorded are worth nothing any more
            until = 0
            sid = Crypto.randomId()
            n = 0
            peer = ""
            over = []
            sent = []
            lagging = false
        }
        if signal.to != sid {
            if now - greetedAt < BackupSender.greetingPause { return .none }
            greetedAt = now
            return .greeting
        }
        if over.contains(signal.sid) || (signal.sid == peer && signal.n <= lastAsk) { return .none }
        if signal.sid != peer {
            if !peer.isEmpty { over.insert(peer) }
            sent = []
            lagging = false
        }
        sent.removeAll { $0.n <= (signal.re ?? Int.max) }
        lagging = sent.first.map { now - $0.at > (lagging ? BackupSender.lagOver : BackupSender.lag) } ?? false
        peer = signal.sid
        lastAsk = signal.n
        until = now + BackupSender.patience
        return .sound
    }

    func greeting(_ ask: Signal) -> Signal { message(ask.sid, ask.n) }

    /**
     * `packets`: see `OpusPackets`. `adpcm`: they are not Opus, but `Adpcm`. If the connection cannot keep up they are left out for
     * a moment: rather gaps than sound that arrives too late. The rest is small and must arrive.
     */
    func sound(_ now: Int64, _ live: [Live], _ packets: Data?, adpcm: Bool = false) -> Signal {
        let data = lagging || sent.filter { $0.sound }.count >= BackupSender.mostWaiting ? nil : packets?.base64EncodedString()
        var s = message(peer, lastAsk)
        s.live = live
        if adpcm { s.adpcm = data } else { s.opus = data }
        sent.append((n: s.n, at: now, sound: data != nil))
        return s
    }

    private func message(_ to: String, _ re: Int) -> Signal {
        n += 1
        var s = Signal.make(Signal.sound, sid: sid, to: to)
        s.n = n
        s.re = re
        return s
    }
}

/** Opus packets of 20 ms, one channel, each with its length in two bytes before it. */
enum OpusPackets {
    static let rate = 48_000
    static let frame = 960
    static let bitrate = 24_000
    /** Two seconds. More than that in one message is a mistake. */
    static let maxPackets = 100
    private static let maxBytes = 36_000

    /** Leaves out the oldest ones if there are too many. Nil if there is nothing. */
    static func join(_ packets: [Data]) -> Data? {
        var size = 0
        var fitting: [Data] = []
        for p in packets.reversed().prefix(maxPackets) {
            size += p.count + 2
            if size > maxBytes { break }
            fitting.append(p)
        }
        var out = Data()
        for p in fitting.reversed() where !p.isEmpty && p.count <= 0xffff {
            out.append(UInt8(p.count >> 8))
            out.append(UInt8(p.count & 0xff))
            out.append(p)
        }
        return out.isEmpty ? nil : out
    }

    /** Empty if the message is damaged. */
    static func split(_ data: Data) -> [Data] {
        let bytes = [UInt8](data)
        var result: [Data] = []
        var at = 0
        while at < bytes.count {
            if at + 2 > bytes.count || result.count == maxPackets { return [] }
            let size = Int(bytes[at]) << 8 | Int(bytes[at + 1])
            at += 2
            if size == 0 || at + size > bytes.count { return [] }
            result.append(Data(bytes[at..<at + size]))
            at += size
        }
        return result
    }

    static func decode(_ base64: String) -> [Data] { Data(base64Encoded: base64).map(split) ?? [] }
}

/** Cuts sound of any rate, one channel, into frames of `OpusPackets.frame` samples with 48 kHz. Not thread safe. */
final class FrameCutter {
    private let onFrame: ([Float]) -> Void
    private var frame: [Float] = []
    private var position = 0.0 // of the next output sample, in input samples; 0 is the last one of the previous call
    private var before: Float = 0
    private var rate = 0

    init(_ onFrame: @escaping ([Float]) -> Void) {
        self.onFrame = onFrame
        frame.reserveCapacity(OpusPackets.frame)
    }

    func onSamples(_ samples: UnsafeBufferPointer<Float>, sampleRate: Int) {
        if sampleRate <= 0 { return }
        if sampleRate != rate {
            rate = sampleRate
            position = 1
        }
        let count = samples.count
        let step = Double(sampleRate) / Double(OpusPackets.rate)
        while position <= Double(count) {
            let i = Int(position)
            let part = Float(position - Double(i))
            let a = i == 0 ? before : samples[i - 1]
            frame.append(part == 0 || i == count ? a : a + (samples[i] - a) * part)
            if frame.count == OpusPackets.frame {
                onFrame(frame)
                frame.removeAll(keepingCapacity: true)
            }
            position += step
        }
        position -= Double(count)
        if count > 0 { before = samples[count - 1] }
    }
}

/** Why the baby is not heard, as far as this phone can tell. */
enum Fault: Equatable {
    case unknown
    /** This phone has no network at all. */
    case here
    /** This phone reaches the server, but the baby phone does not answer. */
    case there
    /** The phones exchange messages, but no sound gets through. */
    case between

    static let recentMs: Int64 = 12_000

    /** `server`: it has answered just now. `baby`: the baby phone has answered just now, over whatever path. */
    static func of(network: Bool, server: Bool, baby: Bool) -> Fault {
        if baby { return .between }
        if !network { return .here }
        return server ? .there : .unknown
    }
}
