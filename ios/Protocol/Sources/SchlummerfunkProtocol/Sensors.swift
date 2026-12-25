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
    static let alertHits = 3

    /** Sensitivity 0 (only screaming) to 100 (everything) as a level in dBFS. */
    static func threshold(_ sensitivity: Int) -> Float { -15 - Float(min(max(sensitivity, 0), 100)) * 0.5 }

    private var loudUntil: Int64 = 0
    private var firstLoud: Int64 = 0
    private var hits = 0
    /** The current noise is more than a single bang. */
    private(set) var alerted = false
    private(set) var open = false

    /** Returns true once when noise has lasted long enough to be an alert. */
    @discardableResult
    func onLevel(_ now: Int64, db: Float, thresholdDb: Float) -> Bool {
        if db >= thresholdDb {
            if now > loudUntil {
                firstLoud = now
                hits = 0
                alerted = false
            }
            hits += 1
            loudUntil = now + NoiseGate.holdMs
        }
        open = now <= loudUntil && loudUntil > 0
        if open && !alerted && hits >= NoiseGate.alertHits && now - firstLoud >= NoiseGate.alertMs {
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
     * `late`: that decision may arrive after the noise. Returns true once per noise.
     */
    @discardableResult
    func onLevel(_ now: Int64, db: Float, threshold: Float, floor: Float?, counts: Bool, late: Bool) -> Bool {
        let limit = max(threshold, floor ?? SILENCE_DB)
        if db >= limit { aboveAt = now }
        let real = counts && (floor == nil || now - aboveAt <= (late ? NoiseAlert.lateMs : 0))
        return gate.onLevel(now, db: real ? max(db, limit) : SILENCE_DB, thresholdDb: limit)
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
