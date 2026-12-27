import Foundation

let SILENCE_DB: Float = -96

/** Measures the microphone and notices when it is dead or muted by the system. Thread safe. */
final class MicMeter {
    enum Status: String { case ok, silent, dead }

    static let deadMs: Int64 = 5_000
    static let silentMs: Int64 = 10_000

    private let clock: () -> Int64
    private let lock = NSLock()
    private var startedAt: Int64
    private var lastSamples: Int64 = 0
    private var lastSignal: Int64 = 0
    private var peak = SILENCE_DB
    private var sum = 0.0
    private var count = 0
    private var window = 960

    init(clock: @escaping () -> Int64 = monotonicMs) {
        self.clock = clock
        startedAt = clock()
    }

    func reset() {
        lock.lock(); defer { lock.unlock() }
        startedAt = clock()
        lastSamples = 0
        lastSignal = 0
        peak = SILENCE_DB
        sum = 0
        count = 0
    }

    /** Something was heard since the last `reset`. Until then `status` may be ok only because it is too early to tell. */
    var proven: Bool {
        lock.lock(); defer { lock.unlock() }
        return lastSignal > 0
    }

    /** Samples between -32768 and 32767, all channels after each other. */
    func onSamples(_ samples: UnsafeBufferPointer<Int16>, sampleRate: Int, channels: Int) {
        lock.lock(); defer { lock.unlock() }
        begin(sampleRate, channels)
        var signal = false
        for s in samples {
            if s != 0 { signal = true }
            add(Double(s))
        }
        if signal { lastSignal = lastSamples }
    }

    /** Samples between -1 and 1. */
    func onSamples(_ samples: UnsafeBufferPointer<Float>, sampleRate: Int, channels: Int) {
        lock.lock(); defer { lock.unlock() }
        begin(sampleRate, channels)
        var signal = false
        for f in samples {
            let s = (Double(f) * 32768).rounded(.towardZero)
            if s != 0 { signal = true }
            add(s)
        }
        if signal { lastSignal = lastSamples }
    }

    func onSamples(_ samples: [Int16], sampleRate: Int, channels: Int) {
        samples.withUnsafeBufferPointer { onSamples($0, sampleRate: sampleRate, channels: channels) }
    }

    private func begin(_ sampleRate: Int, _ channels: Int) {
        lastSamples = clock()
        window = max(1, sampleRate * channels / 50) // 20 ms
    }

    private func add(_ s: Double) {
        sum += s * s
        count += 1
        if count >= window {
            let rms = (sum / Double(count)).squareRoot()
            peak = max(peak, rms < 0.5 ? SILENCE_DB : Float(20 * log10(rms / 32768)))
            sum = 0
            count = 0
        }
    }

    /** Loudest 20 ms since the last call, in dBFS. */
    func takeLevel() -> Float {
        lock.lock(); defer { lock.unlock() }
        let p = peak
        peak = SILENCE_DB
        return p
    }

    func status() -> Status {
        lock.lock(); defer { lock.unlock() }
        let now = clock()
        if now - max(lastSamples, startedAt) > MicMeter.deadMs { return .dead }
        // A real microphone always has some noise. Exact zeros mean that the system muted it.
        if now - max(lastSignal, startedAt) > MicMeter.silentMs { return .silent }
        return .ok
    }
}

/** Decides from the level reports when the baby is noisy. */
final class NoiseGate {
    /** Playback stays on this long after the last noise. */
    static let holdMs: Int64 = 8_000
    /** A single bang is no alert: several loud reports within this time are. */
    static let alertMs: Int64 = 1_000
    /** Three loud reports, a little less because of rounding. */
    private static let alertWeight: Float = 2.99
    /** Reports come every 250 ms, but not exactly. */
    private static let neighbourMs: Int64 = 400
    private static let denseMs: Int64 = 10_000
    private static let denseHits = 17
    /** So much above the threshold a noise is loud enough not to wait. */
    private static let loudDb: Float = 12
    /** A noise at the threshold needs that many times more reports: about 20 seconds of grizzling with pauses. */
    private static let patience: Float = 14

    private static func weight(_ above: Float) -> Float { pow(patience, min(max(above / loudDb, 0), 1) - 1) }

    /** Sensitivity 0 (only screaming) to 100 (everything) as a level in dBFS. */
    static func threshold(_ sensitivity: Int) -> Float { -15 - Float(min(max(sensitivity, 0), 100)) * 0.5 }

    private var loudUntil: Int64 = 0
    private var firstLoud: Int64 = 0
    private var lastLoud: Int64 = -10_000
    private var weight: Float = 0
    /** A loud report without a loud neighbour: perhaps only a click. */
    private var alone: Float = 0
    /** When there were loud reports lately, and what they weigh. */
    private var recent: [(at: Int64, weight: Float)] = []
    /** The current noise is more than a single bang. */
    private(set) var alerted = false
    private(set) var open = false

    /**
     * Returns true once when noise has lasted long enough to be an alert. Loud reports have to follow each other: a clicking
     * microphone or a ticking heater is no baby. But so many of them that the clicks are nearly a noise count as well.
     * `baby`: this was recognised as a baby, so it cannot be a click.
     * `patient`: the quieter the noise is, the longer it has to last.
     */
    @discardableResult
    func onLevel(_ now: Int64, db: Float, thresholdDb: Float, baby: Bool = false, patient: Bool = false) -> Bool {
        if db >= thresholdDb {
            if now > loudUntil {
                firstLoud = now
                weight = 0
                alone = 0
                recent.removeAll()
                alerted = false
            }
            let w = patient ? NoiseGate.weight(db - thresholdDb) : 1
            recent.append((now, w))
            if baby || now - lastLoud <= NoiseGate.neighbourMs {
                weight += w + alone
                alone = 0
            } else { alone = w }
            lastLoud = now
            loudUntil = now + NoiseGate.holdMs
        }
        while let first = recent.first, now - first.at > NoiseGate.denseMs { recent.removeFirst() }
        open = now <= loudUntil && loudUntil > 0
        let enough = weight >= NoiseGate.alertWeight || (recent.count >= NoiseGate.denseHits && recent.reduce(0) { $0 + $1.weight } >= NoiseGate.alertWeight)
        if open && !alerted && enough && now - firstLoud >= NoiseGate.alertMs {
            alerted = true
            return true
        }
        return false
    }
}

/**
 * How loud the soothing sound of the baby phone is at its own microphone, so that it does not count as a noisy baby.
 * Takes the quietest moments: between two cries only the sound itself remains. In doubt the baby counts.
 */
final class SoundFloor {
    private static let window = 120
    private static let settleMs: Int64 = 2_000
    private static let firstMs: Int64 = 5_000
    private static let learnMs: Int64 = 30_000
    static let marginDb: Float = 8
    /** Something this loud always counts, whatever is playing. */
    static let limitDb: Float = -20

    private var levels: [Float] = []
    private var change: Int64 = -1
    private var startedAt: Int64 = 0
    private var learned: Float?

    /**
     * Returns from which level on a noise is louder than the sound. Nil: there is no sound.
     * `changedAt`: when the sound started or became louder or quieter.
     */
    func onLevel(_ now: Int64, db: Float, playing: Bool, changedAt: Int64) -> Float? {
        if !playing {
            change = -1
            return nil
        }
        if changedAt != change {
            change = changedAt
            startedAt = now
            learned = nil
            levels.removeAll()
        }
        if now - startedAt >= SoundFloor.settleMs { levels.append(db) } // it does not start at once
        if levels.count > SoundFloor.window { levels.removeFirst() }
        if now - startedAt < SoundFloor.firstMs || levels.isEmpty { return SoundFloor.limitDb }
        let quietest = levels.sorted()[levels.count / 20]
        let known = learned
        // Later it never rises: a baby that cries for long must not become part of the sound.
        if known == nil && now - startedAt >= SoundFloor.learnMs { learned = quietest }
        return min((known.map { min(quietest, $0) } ?? quietest) + SoundFloor.marginDb, SoundFloor.limitDb)
    }
}

/** Decides when somebody has to be told that the baby is noisy, also while a soothing sound plays. */
final class NoiseAlert {
    private static let lateMs: Int64 = 2_500
    private let gate = NoiseGate()
    private var aboveAt: Int64 = -10_000

    /** The baby is noisy right now, and it was more than a single bang. */
    var active: Bool { gate.open && gate.alerted }

    /**
     * `floor`: of `SoundFloor`. `counts`: the noise is louder than `threshold` and was not ignored.
     * `late`: that decision may arrive after the noise. `baby` and `patient`: see `NoiseGate.onLevel`. Returns true once per noise.
     */
    @discardableResult
    func onLevel(_ now: Int64, db: Float, threshold: Float, floor: Float?, counts: Bool, late: Bool, baby: Bool = false, patient: Bool = false) -> Bool {
        let limit = max(threshold, floor ?? SILENCE_DB)
        if db >= limit { aboveAt = now }
        let real = counts && (floor == nil || now - aboveAt <= (late ? NoiseAlert.lateMs : 0))
        return gate.onLevel(now, db: real ? max(db, limit) : SILENCE_DB, thresholdDb: limit, baby: baby, patient: patient)
    }
}

/**
 * The parents have put the baby to bed and hear by themselves that it still cries. Noise alerts wait until it was quiet for a
 * while. This ends by itself, because nobody remembers to switch the alerts on again.
 */
final class AlertPause {
    static let quietMs: Int64 = 5 * 60_000
    static let longestMs: Int64 = 45 * 60_000

    private var since: Int64?
    private var quietSince: Int64 = 0

    var on: Bool { since != nil }

    func start(_ now: Int64) {
        since = now
        quietSince = now
    }

    func stop() { since = nil }

    /** Returns true when the pause has just ended by itself. */
    func update(_ now: Int64, noisy: Bool) -> Bool {
        guard let start = since else { return false }
        if noisy { quietSince = now }
        if now - quietSince < AlertPause.quietMs && now - start < AlertPause.longestMs { return false }
        since = nil
        return true
    }

    /** Milliseconds until it ends: if it stays quiet, and at the latest. */
    func left(_ now: Int64) -> (quiet: Int64, latest: Int64)? {
        guard let start = since else { return nil }
        let latest = max(start + AlertPause.longestMs - now, 0)
        return (min(max(quietSince + AlertPause.quietMs - now, 0), latest), latest)
    }
}

/** Compares small brightness images. The caller scales camera frames down to `width` x `height`. */
final class MotionDetector {
    static let width = 32
    static let height = 24
    static let pauseMs: Int64 = 30_000
    private static let pixelLimit: Float = 14
    private static let share: [Float] = [0.10, 0.04, 0.015]

    private var background: [Float]?
    private var hits = 0
    private var quietUntil: Int64 = 0

    /** `level` 1 (large movements) to 3 (small). Returns true for a new motion alert. */
    func onImage(_ now: Int64, luma: [Int], level: Int) -> Bool {
        precondition(luma.count == MotionDetector.width * MotionDetector.height)
        guard var old = background else {
            background = luma.map { Float($0) }
            return false
        }
        // Remove brightness changes of the whole picture: exposure, clouds, a lamp.
        let shift = luma.indices.map { Float(luma[$0]) - old[$0] }.sorted()[luma.count / 2]
        var changed = 0
        for i in luma.indices {
            if abs(Float(luma[i]) - old[i] - shift) > MotionDetector.pixelLimit { changed += 1 }
            old[i] += (Float(luma[i]) - old[i]) * 0.3
        }
        background = old
        let share = Float(changed) / Float(luma.count)
        // Nearly everything changed: the phone was moved or the light was switched on.
        let moving = share >= MotionDetector.share[min(max(level, 1), 3) - 1] && share < 0.7
        hits = moving ? hits + 1 : 0
        if hits < 2 || now < quietUntil { return false }
        quietUntil = now + MotionDetector.pauseMs
        return true
    }

    func reset() {
        background = nil
        hits = 0
    }
}
