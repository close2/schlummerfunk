import Foundation

/**
 * `urgent`: the baby cannot be heard, this may wake the parents. Everything else gets a gentle chime.
 * `repeats`: rings again some minutes after it was silenced. `brief`: becomes quiet by itself.
 * `reminds`: comes back now and then until somebody has confirmed it.
 */
enum AlarmReason: String, Codable, CaseIterable {
    /** The connection worked and is gone: no heartbeat or no sound from the baby phone. */
    case connection
    /** The microphone delivers nothing, or only digital silence. */
    case microphone
    case babyHot
    /** This phone cannot play what it receives. */
    case playback
    /** The volume of this phone is at zero. */
    case muted
    /** The sound of the baby has moved to headphones, a car or the like. */
    case output
    /** "Do not disturb" silences this app. Perhaps only the screen can still tell. */
    case disturbed
    /** There was no connection since the start. Probably somebody is setting things up and holds the phone, but maybe not. */
    case notConnected
    /** Somebody has pressed "stop" on the baby phone. */
    case stopped
    case noise
    case motion
    case babyBattery
    case babyUnplugged
    case parentBattery
    /** The app on this phone was ended and has been opened again. If the connection does not return, that rings, too. */
    case watchdog

    var urgent: Bool { [.connection, .microphone, .babyHot, .playback].contains(self) }
    var repeats: Bool { [.connection, .microphone, .playback, .noise].contains(self) }
    var brief: Bool { [.muted, .output, .disturbed, .notConnected, .stopped].contains(self) }
    var reminds: Bool { [.disturbed, .notConnected].contains(self) }
}

enum LinkHealth: String, Codable { case waiting, ok, warning, lost }

/** Turns "when did I last hear from the baby phone" into a health. */
final class LinkWatch {
    static let firstConnectMs: Int64 = 60_000

    private let startedAt: Int64
    private var last: Int64?

    init(startedAt: Int64) { self.startedAt = startedAt }

    func alive(_ now: Int64) { last = now }

    func health(_ now: Int64, warnMs: Int64, alarmMs: Int64) -> LinkHealth {
        guard let last = last else { return now - startedAt >= max(alarmMs, LinkWatch.firstConnectMs) ? .lost : .waiting }
        let silent = now - last
        if silent >= alarmMs { return .lost }
        if silent >= warnMs { return .warning }
        return .ok
    }
}

struct Ringing: Hashable, Codable {
    let source: String
    let reason: AlarmReason
}

/**
 * Remembers which problems exist and which of them the user has silenced.
 * A silenced connection or microphone problem rings again after `repeatMs` if it still exists.
 */
final class AlarmBook {
    private final class Entry {
        let key: Ringing
        var silencedAt: Int64?
        var since: Int64?
        var confirmed = false
        init(_ key: Ringing) { self.key = key }
    }

    private let repeatMs: Int64
    private let briefMs: Int64
    private let remindMs: Int64
    private var entries: [Entry] = []

    init(repeatMs: Int64 = 5 * 60_000, briefMs: Int64 = 20_000, remindMs: Int64 = 10 * 60_000) {
        self.repeatMs = repeatMs
        self.briefMs = briefMs
        self.remindMs = remindMs
    }

    /** Returns true if this is a new problem. */
    @discardableResult
    func set(_ source: String, _ reason: AlarmReason, _ active: Bool) -> Bool {
        let key = Ringing(source: source, reason: reason)
        if !active {
            entries.removeAll { $0.key == key }
            return false
        }
        if entries.contains(where: { $0.key == key }) { return false }
        entries.append(Entry(key))
        return true
    }

    func silence(_ now: Int64) {
        for e in entries {
            if e.silencedAt == nil { e.silencedAt = now }
            e.confirmed = true
        }
    }

    func forget(_ source: String) { entries.removeAll { $0.key.source == source } }

    func ringing(_ now: Int64) -> [Ringing] {
        entries.compactMap { entry in
            let since: Int64
            if let s = entry.since { since = s } else { since = now; entry.since = now }
            if entry.key.reason.brief && entry.silencedAt == nil && now - since >= briefMs { entry.silencedAt = now }
            let silenced = entry.silencedAt
            if let s = silenced, entry.key.reason.repeats, now - s >= repeatMs {
                entry.silencedAt = nil
                entry.since = now
            }
            if let s = silenced, entry.key.reason.reminds, !entry.confirmed, now - s >= remindMs {
                entry.silencedAt = nil
                entry.since = now
            }
            return entry.silencedAt == nil ? entry.key : nil
        }
    }

    /** For how long it has been ringing. */
    func age(_ source: String, _ reason: AlarmReason, _ now: Int64) -> Int64 {
        guard let e = entries.first(where: { $0.key == Ringing(source: source, reason: reason) }), e.silencedAt == nil, let since = e.since else { return 0 }
        return now - since
    }

    func active() -> [Ringing] { entries.map { $0.key } }
}

/** Battery warning with hysteresis: rings at 20 % and again at 10 %, never while charging. */
final class BatteryWatch {
    private static let limits = [20, 10, 5]
    private var warnedAt = 101

    /** Nil: unknown. Returns true once for every limit that is crossed. */
    func update(percent: Int?, charging: Bool?) -> Bool {
        guard let percent = percent else { return false }
        if charging == true || percent > 25 {
            warnedAt = 101
            return false
        }
        guard let limit = BatteryWatch.limits.last(where: { percent <= $0 }) else { return false }
        if limit >= warnedAt { return false }
        warnedAt = limit
        return true
    }
}
