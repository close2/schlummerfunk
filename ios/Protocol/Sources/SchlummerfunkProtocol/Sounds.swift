import Foundation

/**
 * The kinds of sound that the phones tell each other about. The ids are part of the protocol.
 * `words`: parts of the names that Apple's sound classifier uses. Android phones recognise the same kinds with another model.
 */
enum SoundKind: String, CaseIterable {
    case cry, voice, cough, dog, cat, bird, traffic, siren, weather, household, bell, music, door, bang
    case smokeAlarm = "smoke_alarm"
    /** Something, but the model is not sure what. */
    case unknown

    var id: String { rawValue }
    /** Comes from a person and therefore is no click. */
    var human: Bool { self == .cry || self == .voice || self == .cough }

    static func of(_ id: String?) -> SoundKind? { id.flatMap { SoundKind(rawValue: $0) } }

    var words: [String] {
        switch self {
        case .cry: return ["crying", "sobbing", "whimper", "wail", "screaming"]
        case .voice: return ["speech", "conversation", "babbling", "shout", "yell", "whispering", "laugh", "giggl", "singing", "humming", "children", "chatter"]
        case .cough: return ["cough", "sneeze", "throat"]
        case .dog: return ["dog", "bark", "growl", "howl"]
        case .cat: return ["cat_", "meow", "purr"]
        case .bird: return ["bird", "chirp", "crow", "pigeon", "owl", "chicken", "rooster"]
        case .traffic: return ["car_", "vehicle", "truck", "bus", "motorcycle", "traffic", "engine", "train", "rail", "aircraft", "airplane", "helicopter", "horn"]
        case .siren: return ["siren", "car_alarm"]
        case .weather: return ["thunder", "rain", "wind"]
        case .household: return ["vacuum", "blender", "hair_dryer", "microwave", "toilet", "fan", "water_tap", "sink", "dishes", "drill", "power_tool", "lawn_mower", "chainsaw"]
        case .bell: return ["bell", "ding", "telephone", "ringtone", "alarm_clock"]
        case .music: return ["music", "instrument", "song", "lullaby", "piano", "guitar"]
        case .door: return ["door", "slam", "knock", "cupboard", "drawer", "creak"]
        case .bang: return ["thump", "bang", "smash", "crash", "shatter", "breaking", "glass", "explosion", "gunshot", "firework", "firecracker"]
        case .smokeAlarm: return ["smoke", "fire_alarm"]
        case .unknown: return []
        }
    }

    /** The kind that a name of the classifier belongs to, as "baby_crying". The kinds that matter most are asked first. */
    static func named(_ identifier: String) -> SoundKind? {
        let name = identifier.lowercased().replacingOccurrences(of: " ", with: "_") + "_"
        if name.hasPrefix("door_bell") || name.hasPrefix("doorbell") { return .bell }
        let order: [SoundKind] = [.smokeAlarm, .cry, .siren, .cough, .voice, .dog, .cat, .bird, .weather, .household, .bell, .door, .bang, .traffic, .music]
        return order.first { kind in kind.words.contains { name.contains($0) } }
    }

    /**
     * Turns the scores of the classifier into a name. The kinds that matter are named even if something else is louder.
     * Nil if nothing is certain enough.
     */
    static func name(scores: [(identifier: String, confidence: Double)]) -> SoundKind? {
        var best: [SoundKind: Double] = [:]
        for s in scores {
            guard let kind = named(s.identifier) else { continue }
            best[kind] = max(best[kind] ?? 0, s.confidence)
        }
        for kind in [SoundKind.smokeAlarm, .cry] where (best[kind] ?? 0) >= 0.3 { return kind }
        guard let top = best.max(by: { $0.value < $1.value }), top.value >= 0.3 else { return nil }
        return top.key
    }
}

/** `other`: certainly not the baby. */
struct Verdict: Equatable {
    let kind: SoundKind
    let other: Bool
}

/** Decides which loud moments count as noise of the baby. In doubt they count. */
final class NoiseFilter {
    /** Longer than recognition takes. After that the noise counts. */
    static let waitMs: Int64 = 2_000
    static let longestMs: Int64 = 5_000
    static let pauseMs: Int64 = 3_000
    /** No more than this much noise is ignored within `budgetWindowMs`. */
    static let budgetMs: Int64 = 10_000
    static let budgetWindowMs: Int64 = 120_000

    private var pendingSince: Int64?
    private var otherSince: Int64?
    private var lastLoud: Int64 = 0
    private var lastCall: Int64 = 0
    private var ignored: [(at: Int64, length: Int64)] = []
    /** Until the baby phone has recognised something, nobody knows whether it can. Then there is nothing to wait for. */
    private var works = true

    /** `verdict`: nil while the baby phone has not decided. Returns true if the parents should hear about it. */
    func counts(_ now: Int64, loud: Bool, verdict: Verdict?) -> Bool {
        let passed = min(max(now - lastCall, 0), 500)
        lastCall = now
        if verdict != nil { works = true }
        if loud { lastLoud = now }
        if now - lastLoud > NoiseFilter.pauseMs || (verdict != nil && verdict?.other == false) { otherSince = nil }
        if verdict?.other == true {
            pendingSince = nil
            if !loud { return false }
            let since: Int64
            if let s = otherSince { since = s } else { since = now; otherSince = now }
            if now - since >= NoiseFilter.longestMs { return true } // a long noise might cover up the baby
            // Short ones again and again: perhaps the model is wrong about this child.
            while let first = ignored.first, now - first.at > NoiseFilter.budgetWindowMs { ignored.removeFirst() }
            if ignored.reduce(0, { $0 + $1.length }) + passed > NoiseFilter.budgetMs { return true }
            ignored.append((now, passed))
            return false
        }
        let pending = pendingSince
        if verdict != nil {
            pendingSince = nil
            return loud || pending != nil
        }
        guard let p = pending else {
            if !loud { return false }
            pendingSince = now
            return !works
        }
        if now - p < NoiseFilter.waitMs { return !works }
        works = false
        if !loud { pendingSince = nil }
        return true
    }
}
