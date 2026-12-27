import Foundation
import XCTest
@testable import SchlummerfunkProtocol

/** A baby phone and a network that can be broken, driven by a fake clock. */
private final class World: ParentLinkActions {
    var now: Int64 = 0
    var signaling = true
    var mediaPath = true
    var babyAlive = true
    /** Sessions break when the path changes, until an ICE restart. */
    var session = ""
    var sessionWorks = false
    var iceRestartHelps = true
    var hellos: [Int64] = []
    var restarts = 0
    var lastAlive: Int64 = -100_000
    var pendingOffer: String?
    lazy var link = ParentLink(actions: self)

    func reset(sid: String) { session = ""; sessionWorks = false; lastAlive = -100_000 }
    func sendHello(sid: String) {
        hellos.append(now)
        if signaling && babyAlive { pendingOffer = sid }
    }
    func sendRestart() {
        restarts += 1
        if signaling && babyAlive && iceRestartHelps && !session.isEmpty { sessionWorks = mediaPath }
    }

    func run(_ ms: Int64) {
        let end = now + ms
        while now < end {
            now += 500
            if let sid = pendingOffer {
                pendingOffer = nil
                if link.onOffer(now, to: sid) { session = sid; sessionWorks = mediaPath }
            }
            if sessionWorks && babyAlive && now % 2000 == 0 { lastAlive = now }
            link.tick(now, alive: now - lastAlive < ParentLink.aliveMs)
        }
    }
}

final class LogicTests: XCTestCase {
    func testConnectsAndStaysConnected() {
        let w = World()
        w.link.start(w.now); w.run(5000)
        XCTAssertEqual(.connected, w.link.state)
        w.run(8 * 3600_000)
        XCTAssertEqual(.connected, w.link.state)
        XCTAssertEqual(1, w.hellos.count); XCTAssertEqual(0, w.restarts)
    }

    func testHealsAfterShortBreak() {
        let w = World()
        w.link.start(w.now); w.run(5000)
        w.sessionWorks = false
        w.run(12_000)
        XCTAssertEqual(.connected, w.link.state)
        XCTAssertTrue(w.now - w.lastAlive < 3000); XCTAssertEqual(1, w.hellos.count, "no new session")
    }

    func testRebuildsWhenRestartDoesNotHelp() {
        let w = World()
        w.link.start(w.now); w.run(5000)
        w.iceRestartHelps = false; w.sessionWorks = false
        w.run(27_000) // below the alarm limit of 30 s
        XCTAssertEqual(.connected, w.link.state)
        XCTAssertTrue(w.hellos.count > 1)
    }

    func testNeverGivesUp() {
        let w = World()
        w.link.start(w.now); w.run(5000)
        w.signaling = false; w.sessionWorks = false; w.mediaPath = false
        w.run(5 * 3600_000)
        let last = Array(w.hellos.suffix(20))
        let recent = zip(last, last.dropFirst()).map { $1 - $0 }
        XCTAssertTrue(recent.allSatisfy { $0 <= 15_000 }, "retries at least every 15 s: \(recent)")
        w.signaling = true; w.mediaPath = true
        w.run(20_000)
        XCTAssertEqual(.connected, w.link.state)
    }

    func testReachableAgainMeansNoWaiting() {
        let w = World()
        w.babyAlive = false
        w.link.start(w.now); w.run(60_000)
        w.babyAlive = true
        w.link.onReachable(w.now); w.run(2500)
        XCTAssertTrue(w.now - w.lastAlive < 2500)
    }

    func testMediaThatNeverConnectsIsRetriedWithNewSession() {
        let w = World()
        w.mediaPath = false
        w.link.start(w.now); w.run(120_000)
        XCTAssertTrue(w.hellos.count >= 5)
        w.mediaPath = true; w.run(30_000)
        XCTAssertEqual(.connected, w.link.state)
    }

    func testNoHurryWhileTheEmergencyPathWorks() {
        let w = World()
        w.mediaPath = false
        w.link.calm = true
        w.link.start(w.now); w.run(10 * 60_000)
        XCTAssertTrue((10...13).contains(w.hellos.count), "\(w.hellos.count)")
        w.link.onFailed(w.now); w.run(1000)
        XCTAssertTrue((10...13).contains(w.hellos.count), "a failure is no reason to hurry")
        w.mediaPath = true
        w.run(5000)
        w.link.onChance(w.now); w.run(5000)
        XCTAssertEqual(.connected, w.link.state, "a relay, for example")
        w.mediaPath = false; w.sessionWorks = false
        w.run(80_000)
        w.link.calm = false; w.mediaPath = true
        w.run(25_000)
        XCTAssertEqual(.connected, w.link.state, "the emergency path is gone as well")
    }

    func testByeStartsOverAtOnce() {
        let w = World()
        w.link.start(w.now); w.run(5000)
        let old = w.link.sid
        w.link.onBye(w.now); w.run(3000)
        XCTAssertNotEqual(old, w.link.sid); XCTAssertEqual(.connected, w.link.state)
        w.link.stop(); w.link.onBye(w.now); XCTAssertEqual(.stopped, w.link.state)
    }

    func testOfferOfAnOldSessionIsIgnored() {
        let w = World()
        w.link.start(w.now)
        XCTAssertFalse(w.link.onOffer(w.now, to: "other")); XCTAssertFalse(w.link.onOffer(w.now, to: nil))
        w.link.stop(); XCTAssertFalse(w.link.onOffer(w.now, to: w.link.sid))
    }

    func testRandomFailuresAlwaysEndConnected() {
        for seed in 0..<200 {
            var random = Seeded(seed)
            let w = World()
            w.link.start(w.now)
            for _ in 0..<40 {
                switch Int.random(in: 0..<6, using: &random) {
                case 0: w.signaling = Bool.random(using: &random)
                case 1: w.mediaPath = Bool.random(using: &random); if !w.mediaPath { w.sessionWorks = false }
                case 2: w.babyAlive = Bool.random(using: &random); if !w.babyAlive { w.sessionWorks = false }
                case 3: w.iceRestartHelps = Bool.random(using: &random)
                case 4: w.link.onNetworkChange(w.now)
                default: w.link.onFailed(w.now)
                }
                w.run(Int64.random(in: 1..<60, using: &random) * 500)
            }
            w.signaling = true; w.mediaPath = true; w.babyAlive = true
            w.run(60_000)
            XCTAssertEqual(.connected, w.link.state, "seed \(seed)")
            XCTAssertTrue(w.now - w.lastAlive < 3000, "seed \(seed)")
        }
    }

    func testLinkHealth() {
        let w = LinkWatch(startedAt: 0)
        XCTAssertEqual(.waiting, w.health(59_000, warnMs: 10_000, alarmMs: 30_000))
        XCTAssertEqual(.lost, w.health(60_000, warnMs: 10_000, alarmMs: 30_000))
        w.alive(70_000)
        XCTAssertEqual(.ok, w.health(79_000, warnMs: 10_000, alarmMs: 30_000))
        XCTAssertEqual(.warning, w.health(80_000, warnMs: 10_000, alarmMs: 30_000))
        XCTAssertEqual(.lost, w.health(100_000, warnMs: 10_000, alarmMs: 30_000))
    }

    func testSilencedConnectionAlarmComesBack() {
        let book = AlarmBook(repeatMs: 300_000)
        XCTAssertTrue(book.set("a", .connection, true))
        XCTAssertFalse(book.set("a", .connection, true))
        book.set("a", .motion, true)
        XCTAssertEqual(2, book.ringing(0).count)
        book.silence(0)
        XCTAssertTrue(book.ringing(299_999).isEmpty)
        XCTAssertEqual([Ringing(source: "a", reason: .connection)], book.ringing(300_000))
        book.set("a", .connection, false)
        XCTAssertTrue(book.ringing(300_001).isEmpty)
        XCTAssertTrue(book.set("a", .connection, true), "a new problem rings at once")
        XCTAssertEqual(1, book.ringing(300_002).count)
    }

    func testGentleHintsEndByThemselves() {
        let book = AlarmBook(repeatMs: 300_000, briefMs: 20_000)
        book.set("a", .stopped, true)
        XCTAssertEqual(1, book.ringing(1000).count)
        XCTAssertEqual(1, book.ringing(20_999).count)
        XCTAssertTrue(book.ringing(21_000).isEmpty)
        book.set("a", .stopped, true)
        XCTAssertTrue(book.ringing(400_000).isEmpty, "does not start again")
        XCTAssertEqual(1, book.active().count, "but stays visible")
        book.set("a", .connection, true)
        XCTAssertEqual(1, book.ringing(500_000).count, "a real alarm goes on")
        XCTAssertEqual(1, book.ringing(900_000).count)
        XCTAssertEqual([.connection, .microphone, .babyHot, .playback], AlarmReason.allCases.filter { $0.urgent })
        XCTAssertEqual([.connection, .microphone, .playback, .noise], AlarmReason.allCases.filter { $0.repeats })
        XCTAssertEqual([.muted, .output, .disturbed, .notConnected, .stopped], AlarmReason.allCases.filter { $0.brief })
    }

    func testMissingBabyPhoneIsNotForgotten() {
        let book = AlarmBook(repeatMs: 300_000, briefMs: 20_000, remindMs: 600_000)
        book.set("a", .notConnected, true)
        XCTAssertEqual(1, book.ringing(0).count)
        XCTAssertTrue(book.ringing(20_000).isEmpty)
        XCTAssertTrue(book.ringing(619_999).isEmpty)
        XCTAssertEqual(1, book.ringing(620_000).count, "reminds")
        XCTAssertEqual(1, book.ringing(639_999).count)
        XCTAssertTrue(book.ringing(640_000).isEmpty, "briefly")
        book.silence(641_000)
        XCTAssertTrue(book.ringing(9_000_000).isEmpty, "somebody knows about it")
    }

    func testBatteryWarnsOncePerLimit() {
        let b = BatteryWatch()
        let warned = stride(from: 100, through: 1, by: -1).filter { b.update(percent: $0, charging: false) }
        XCTAssertEqual([20, 10, 5], warned)
        XCTAssertFalse(b.update(percent: 5, charging: true)); XCTAssertTrue(b.update(percent: 5, charging: false)); XCTAssertFalse(b.update(percent: nil, charging: nil))
    }

    private func tone(_ amplitude: Int, samples: Int = 480) -> [Int16] {
        (0..<samples).map { Int16(Double(amplitude) * sin(2 * Double.pi * 1000 * Double($0) / 48000)) }
    }

    func testMicLevelAndFailures() {
        var now: Int64 = 0
        let mic = MicMeter { now }
        func feed(_ ms: Int, _ amplitude: Int) { for _ in 0..<(ms / 10) { now += 10; mic.onSamples(tone(amplitude), sampleRate: 48000, channels: 1) } }
        feed(1000, 32767)
        XCTAssertEqual(-3, mic.takeLevel(), accuracy: 0.2)
        feed(1000, 33)
        XCTAssertEqual(-63, mic.takeLevel(), accuracy: 1.5)
        XCTAssertEqual(.ok, mic.status())
        feed(9000, 0); XCTAssertEqual(.ok, mic.status())
        feed(2000, 0); XCTAssertEqual(.silent, mic.status())
        feed(20, 5); XCTAssertEqual(.ok, mic.status())
        now += 6000; XCTAssertEqual(.dead, mic.status())
        mic.reset(); XCTAssertEqual(.ok, mic.status())
    }

    /** iPhones deliver numbers between -1 and 1. */
    func testMicLevelOfFloats() {
        var now: Int64 = 0
        let mic = MicMeter { now }
        func feed(_ ms: Int, _ amplitude: Float) {
            let block = tone(32767).map { Float($0) / 32768 * amplitude }
            for _ in 0..<(ms / 10) { now += 10; block.withUnsafeBufferPointer { mic.onSamples($0, sampleRate: 48000, channels: 1) } }
        }
        feed(1000, 1)
        XCTAssertEqual(-3, mic.takeLevel(), accuracy: 0.2)
        XCTAssertTrue(mic.proven)
        feed(11_000, 0); XCTAssertEqual(.silent, mic.status())
        XCTAssertEqual(SILENCE_DB, mic.takeLevel() < -90 ? SILENCE_DB : 0)
        feed(20, 0.001); XCTAssertEqual(.ok, mic.status())
    }

    func testNoiseGate() {
        let gate = NoiseGate()
        let limit = NoiseGate.threshold(50)
        XCTAssertEqual(-40, limit)
        var alerts = 0
        func feed(_ from: Int64, _ to: Int64, _ db: Float) { for t in stride(from: from, to: to, by: 250) where gate.onLevel(t, db: db, thresholdDb: limit) { alerts += 1 } }
        feed(0, 5000, -60); XCTAssertFalse(gate.open)
        gate.onLevel(5000, db: -10, thresholdDb: limit); XCTAssertTrue(gate.open) // one bang
        feed(5250, 20_000, -60); XCTAssertFalse(gate.open); XCTAssertEqual(0, alerts)
        feed(20_000, 30_000, -20); XCTAssertEqual(1, alerts, "one alert per crying")
        feed(30_000, 60_000, -60); feed(60_000, 62_000, -20); XCTAssertEqual(2, alerts)
    }

    /** Runs a gate in steps of 250 ms. Returns after how many seconds it alerts, or nil. */
    private func alertAfter(_ seconds: Int, patient: Bool = false, baby: Bool = false, _ level: (Int) -> Float) -> Float? {
        let gate = NoiseGate()
        return (0..<(seconds * 4)).first { gate.onLevel(100_000 + Int64($0) * 250, db: level($0), thresholdDb: -40, baby: baby, patient: patient) }.map { Float($0) / 4 }
    }

    func testClicksAreNoBaby() throws {
        for every in [3, 4, 5, 8, 12, 28] { XCTAssertNil(alertAfter(1800) { $0 % every == 0 ? -10 : -70 }, "click every \(every) reports") }
        XCTAssertNil(alertAfter(1800) { $0 % 40 < 2 ? -10 : -70 }, "a click on the border of two reports, now and then")
        XCTAssertEqual(1, alertAfter(60) { $0 % 6 < 5 ? -10 : -70 }, "crying")
        XCTAssertLessThanOrEqual(try XCTUnwrap(alertAfter(60) { $0 % 12 < 2 ? -35 : -70 }), 4, "short whimpers")
        XCTAssertLessThanOrEqual(try XCTUnwrap(alertAfter(60) { $0 % 2 == 0 ? -10 : -70 }), 9, "so many clicks that they are a noise")
        XCTAssertLessThanOrEqual(try XCTUnwrap(alertAfter(60, baby: true) { $0 % 6 == 0 ? -10 : -70 }), 3, "recognised as a baby")
        XCTAssertNil(alertAfter(60) { $0 == 20 ? -5 : -70 }, "a bang")
    }

    func testLouderRingsSooner() throws {
        func grizzle(_ db: Float) throws -> Float { try XCTUnwrap(alertAfter(120, patient: true) { $0 % 4 < 2 ? db : -70 }) }
        XCTAssertLessThanOrEqual(try grizzle(-20), 1.5)
        XCTAssertTrue((3...8).contains(try grizzle(-34)))
        XCTAssertTrue((15...25).contains(try grizzle(-40)))
        XCTAssertTrue((8...13).contains(try XCTUnwrap(alertAfter(60, patient: true) { _ in -40 })), "quiet, but without a pause")
        XCTAssertLessThanOrEqual(try XCTUnwrap(alertAfter(60) { _ in -40 }), 1, "without the option as before")
        XCTAssertEqual(6, try XCTUnwrap(alertAfter(60, patient: true) { $0 < 20 ? -40 : -10 }), accuracy: 1, "the scream at the end counts at once")
    }

    func testAlertsWaitUntilTheBabySleeps() {
        let min: Int64 = 60_000
        let pause = AlertPause()
        XCTAssertFalse(pause.on); XCTAssertFalse(pause.update(0, noisy: true)); XCTAssertNil(pause.left(0))
        pause.start(0)
        XCTAssertEqual(5 * min, pause.left(0)?.quiet); XCTAssertEqual(45 * min, pause.left(0)?.latest)
        XCTAssertFalse(pause.update(4 * min, noisy: true)); XCTAssertFalse(pause.update(8 * min, noisy: false)); XCTAssertTrue(pause.on)
        XCTAssertEqual(1 * min, pause.left(8 * min)?.quiet); XCTAssertEqual(37 * min, pause.left(8 * min)?.latest)
        XCTAssertTrue(pause.update(9 * min, noisy: false)); XCTAssertFalse(pause.on); XCTAssertFalse(pause.update(9 * min + 1, noisy: false))
        pause.start(0)
        for t in 0..<45 { XCTAssertFalse(pause.update(Int64(t) * min, noisy: true)) }
        XCTAssertTrue(pause.update(45 * min, noisy: true), "not for the whole night, however much it cries")
        pause.start(0); pause.stop(); XCTAssertFalse(pause.update(50 * min, noisy: false))
    }

    func testSoothingSoundIsNotTheBaby() {
        let limit = NoiseGate.threshold(50)
        var random = Seeded(3)
        /** Runs a night in steps of 250 ms and returns the seconds in which somebody would be told. */
        func alerts(_ seconds: Int, late: Bool = false, playing: (Int) -> Bool = { _ in true }, changed: (Int) -> Int64 = { _ in 1 }, level: (Int) -> Float) -> [Int] {
            let floor = SoundFloor(), alert = NoiseAlert()
            var result = Set<Int>()
            for i in 0..<(seconds * 4) {
                let s = i / 4, now = Int64(100_000 + i * 250)
                let db = level(i)
                alert.onLevel(now, db: db, threshold: limit, floor: floor.onLevel(now, db: db, playing: playing(s), changedAt: changed(s)), counts: db >= limit, late: late)
                if alert.active { result.insert(s) }
            }
            return result.sorted()
        }
        func rain(_ db: Float) -> Float { db + Float(Int.random(in: -10...10, using: &random)) / 10 }
        /** Cries of about a second with a short breath in between. */
        func cry(_ i: Int, _ db: Float, _ behind: Float) -> Float { i % 6 < 5 ? db : rain(behind) }

        XCTAssertEqual([], alerts(3600) { _ in rain(-32) }, "rain alone")
        XCTAssertTrue(alerts(20, playing: { _ in false }) { _ in rain(-32) }.count > 15, "without any sound it is a baby")
        let cries = alerts(400) { i in (200...260).contains(i / 4) ? cry(i, -22, -32) : rain(-32) }
        XCTAssertTrue((200...203).contains(cries.first ?? 0) && (260...269).contains(cries.last ?? 0) && cries.count > 60, "\(cries)")
        let early = alerts(120) { cry($0, -22, -35) }
        XCTAssertTrue((early.first ?? 99) < 10 && early.count > 100, "the baby cries already when the sound starts")
        XCTAssertTrue(alerts(3600) { $0 / 4 < 60 ? rain(-35) : -25 }.contains(3590), "and never becomes part of it")
        XCTAssertTrue(alerts(60) { _ in -12 }.count > 50, "very loud next to very loud")
        XCTAssertEqual([], alerts(600, changed: { $0 < 300 ? 1 : 2 }) { rain($0 / 4 < 300 ? -38 : -30) }, "louder on purpose")
        let after = alerts(400, playing: { $0 < 200 }) { $0 / 4 < 200 ? rain(-32) : $0 / 4 > 300 ? -36 : -60 }
        XCTAssertTrue((300...305).contains(after.min() ?? 0), "after the sound")
        XCTAssertEqual([], alerts(300) { $0 == 800 ? -15 : rain(-32) }, "a bang")
        XCTAssertTrue(alerts(300, late: true) { i in (200...220).contains(i / 4) ? cry(i, -22, -32) : rain(-32) }.contains { (200...204).contains($0) }, "late decision of the filter")
    }

    func testNoiseRingsAgain() {
        let book = AlarmBook(repeatMs: 300_000)
        book.set("a", .noise, true)
        _ = book.ringing(0)
        XCTAssertEqual(70_000, book.age("a", .noise, 70_000))
        book.silence(70_000)
        XCTAssertEqual(0, book.age("a", .noise, 80_000))
        XCTAssertTrue(book.ringing(369_000).isEmpty)
        XCTAssertEqual(1, book.ringing(370_000).count)
        XCTAssertEqual(1_000, book.age("a", .noise, 371_000), "gentle again")
    }

    func testMotion() {
        let size = MotionDetector.width * MotionDetector.height
        var random = Seeded(1)
        func scene(_ light: Int, _ movedPixels: Int = 0) -> [Int] { (0..<size).map { 80 + light + Int.random(in: -4...4, using: &random) + ($0 < movedPixels ? 60 : 0) } }
        let d = MotionDetector()
        var now: Int64 = 0
        func feed(_ n: Int, light: Int = 0, moved: Int = 0) -> Int {
            (1...n).filter { now += 500; return d.onImage(now, luma: scene(light, $0 % 2 == 0 ? moved : 0), level: 2) }.count
        }
        XCTAssertEqual(0, feed(200), "noise of the camera")
        XCTAssertEqual(0, feed(20, light: 70), "light goes on")
        XCTAssertEqual(1, feed(20, light: 70, moved: 80))
        XCTAssertEqual(0, feed(20, light: 70, moved: 80), "pause between alerts")
        XCTAssertEqual(1, feed(60, light: 70, moved: 80))
    }

    // Noise filter

    private let dog = Verdict(kind: .dog, other: true)
    private let baby = Verdict(kind: .cry, other: false)

    func testUndecidedNoiseCountsAfterAWhile() {
        let f = NoiseFilter()
        XCTAssertFalse(f.counts(0, loud: true, verdict: nil)); XCTAssertFalse(f.counts(1750, loud: true, verdict: nil)); XCTAssertTrue(f.counts(2000, loud: true, verdict: nil))
        let g = NoiseFilter()
        XCTAssertFalse(g.counts(0, loud: true, verdict: nil)); XCTAssertFalse(g.counts(500, loud: false, verdict: nil))
        XCTAssertTrue(g.counts(2000, loud: false, verdict: nil)); XCTAssertFalse(g.counts(2250, loud: false, verdict: nil))
        // The baby is recognised after the sound has ended.
        let h = NoiseFilter()
        XCTAssertFalse(h.counts(0, loud: true, verdict: nil)); XCTAssertTrue(h.counts(500, loud: false, verdict: baby)); XCTAssertFalse(h.counts(750, loud: false, verdict: baby))
    }

    func testDogIsIgnoredButNotForLong() {
        let f = NoiseFilter()
        XCTAssertFalse(f.counts(0, loud: true, verdict: nil)); XCTAssertFalse(f.counts(1000, loud: true, verdict: dog)); XCTAssertFalse(f.counts(3000, loud: false, verdict: nil))
        XCTAssertFalse(f.counts(5750, loud: true, verdict: dog))
        let g = NoiseFilter()
        XCTAssertEqual(5000, stride(from: Int64(0), through: 8000, by: 250).first { g.counts($0, loud: true, verdict: dog) })
        // The baby starts while the dog is still barking.
        let h = NoiseFilter()
        _ = h.counts(0, loud: true, verdict: dog)
        XCTAssertTrue(h.counts(250, loud: true, verdict: baby))
    }

    func testRepeatedShortNoiseIsNotIgnoredForever() {
        // Two seconds of "dog", four seconds of quiet, again and again: the model could be wrong about this child.
        let f = NoiseFilter()
        let counted = stride(from: Int64(0), through: 60_000, by: 250).first { t in f.counts(t, loud: t % 6000 < 2000, verdict: t % 6000 < 2000 ? dog : nil) }
        XCTAssertTrue((20_000...40_000).contains(counted ?? 0), "\(String(describing: counted))")
        let rare = NoiseFilter()
        XCTAssertNil(stride(from: Int64(0), through: 600_000, by: 250).first { t in rare.counts(t, loud: t % 60_000 < 2000, verdict: t % 60_000 < 2000 ? dog : nil) })
    }

    func testWithoutRecognitionNothingIsDelayedAgain() {
        let f = NoiseFilter()
        XCTAssertEqual(2000, stride(from: Int64(0), through: 5000, by: 250).first { f.counts($0, loud: true, verdict: nil) })
        _ = f.counts(6000, loud: false, verdict: nil)
        XCTAssertTrue(f.counts(20_000, loud: true, verdict: nil))
        _ = f.counts(20_250, loud: true, verdict: baby)
        _ = f.counts(20_500, loud: false, verdict: nil)
        XCTAssertFalse(f.counts(40_000, loud: true, verdict: nil), "works after all")
    }

    func testSoundsGetTheirNames() {
        XCTAssertEqual(.cry, SoundKind.named("baby_crying"))
        XCTAssertEqual(.cry, SoundKind.named("crying_sobbing"))
        XCTAssertEqual(.dog, SoundKind.named("dog_bark"))
        XCTAssertEqual(.bell, SoundKind.named("door_bell"))
        XCTAssertEqual(.door, SoundKind.named("door_slam"))
        XCTAssertEqual(.smokeAlarm, SoundKind.named("smoke_detector"))
        XCTAssertEqual(.siren, SoundKind.named("police_siren"))
        XCTAssertEqual(.voice, SoundKind.named("speech"))
        XCTAssertEqual(.cat, SoundKind.named("cat_meow"))
        XCTAssertNil(SoundKind.named("silence"))
        XCTAssertEqual("smoke_alarm", SoundKind.smokeAlarm.id)
        XCTAssertEqual(.smokeAlarm, SoundKind.of("smoke_alarm"))
        // A crying baby is named even next to louder music.
        XCTAssertEqual(.cry, SoundKind.name(scores: [("music", 0.9), ("baby_crying", 0.35)]))
        XCTAssertEqual(.music, SoundKind.name(scores: [("music", 0.9), ("baby_crying", 0.1)]))
        XCTAssertNil(SoundKind.name(scores: [("music", 0.2), ("silence", 0.9)]))
        for kind in SoundKind.allCases where kind != .unknown { XCTAssertFalse(kind.words.isEmpty) }
    }
}
