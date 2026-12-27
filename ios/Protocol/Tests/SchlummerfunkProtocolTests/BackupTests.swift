import Foundation
import XCTest
@testable import SchlummerfunkProtocol

final class BackupTests: XCTestCase {
    private let asker = BackupAsker()
    private let sender = BackupSender()
    private let level = Live(k: Live.level, db: -50)

    /** Until sound flows. Returns the time. */
    private func connect(_ start: Int64) throws -> Int64 {
        asker.start(start)
        let first = try XCTUnwrap(asker.tick(start))
        XCTAssertNil(first.to, "nobody is known yet")
        XCTAssertEqual(.greeting, sender.onAsk(start + 100, first), "a request alone gets no sound")
        XCTAssertFalse(sender.active(start + 100))
        XCTAssertTrue(asker.accepts(start + 200, sender.greeting(first)))
        let second = try XCTUnwrap(asker.tick(start + 200)) // at once
        XCTAssertEqual(.sound, sender.onAsk(start + 300, second))
        return start + 300
    }

    func testSoundFlowsAndEnds() throws {
        var now = try connect(1000)
        for _ in 0..<30 {
            now += 1000
            if let ask = asker.tick(now) { XCTAssertEqual(.sound, sender.onAsk(now, ask)) }
            XCTAssertTrue(sender.active(now))
            let s = sender.sound(now, [level], Data([0, 1, 5]))
            XCTAssertTrue(asker.accepts(now, s))
            XCTAssertFalse(asker.accepts(now, s), "the copy through the LAN")
        }
        asker.stop()
        XCTAssertNil(asker.tick(now + 5000))
        XCTAssertFalse(sender.active(now + BackupSender.patience))
        XCTAssertFalse(asker.accepts(now, sender.sound(now, [], nil)), "late sound after the end")
    }

    func testOldSoundIsRefused() throws {
        let now = try connect(1000)
        let recorded = sender.sound(now, [level], Data([0, 1, 5]))
        XCTAssertFalse(asker.accepts(now + BackupAsker.freshMs + 200, recorded), "held back for too long")
        XCTAssertTrue(asker.accepts(now + 5000, sender.sound(now, [], nil)))
        XCTAssertFalse(asker.accepts(now + 5000, recorded), "an older one after a newer one")
        // The next night.
        asker.stop()
        _ = try connect(100_000)
        XCTAssertFalse(asker.accepts(100_400, recorded))
        var strange = sender.sound(100_400, [], nil)
        strange.re = nil
        XCTAssertFalse(asker.accepts(100_400, strange), "without a request")
        strange.re = 99
        XCTAssertFalse(asker.accepts(100_400, strange), "answer to a request that never was")
    }

    func testRecordedRequestsSwitchNothingOn() throws {
        let now = try connect(1000)
        let ask = try XCTUnwrap(asker.tick(now + 2000))
        XCTAssertEqual(.sound, sender.onAsk(now + 2000, ask))
        XCTAssertEqual(BackupSender.Reply.none, sender.onAsk(now + 2100, ask), "twice")
        let later = now + 2000 + BackupSender.patience + 1000
        XCTAssertEqual(.greeting, sender.onAsk(later, ask), "only the id")
        XCTAssertFalse(sender.active(later))
        XCTAssertEqual(BackupSender.Reply.none, sender.onAsk(later + 10, ask), "not a flood of answers")
    }

    func testRecordedRequestsOfTwoInterruptions() throws {
        let now = try connect(1000)
        let x = try XCTUnwrap(asker.tick(now + 2000))
        XCTAssertEqual(.sound, sender.onAsk(now + 2000, x))
        var y = x // a newer interruption
        y.sid = "another"
        XCTAssertEqual(.sound, sender.onAsk(now + 3000, y))
        for t in stride(from: now + 4000, to: now + 60_000, by: 1000) {
            for old in [x, y] { XCTAssertNotEqual(.sound, sender.onAsk(t, old)) }
        }
        XCTAssertFalse(sender.active(now + 60_000))
    }

    func testSinglePacketsDoNotEndIt() {
        for (pause, expected) in [(2000, 0), (7000, 1), (8000, 1), (10_000, 1)] as [(Int64, Int)] {
            let backup = BackupSwitch(startedAt: 0)
            var last = false
            var count = 0
            for now in stride(from: Int64(500), through: 300_000, by: 500) {
                let on = backup.needed(now, heard: now / pause * pause)
                if on != last { count += 1 }
                last = on
            }
            XCTAssertEqual(expected, count, "\(pause)")
        }
        let backup = BackupSwitch(startedAt: 0)
        XCTAssertFalse(backup.needed(5500, heard: 0))
        XCTAssertTrue(backup.needed(6000, heard: 0))
        for now in stride(from: Int64(6500), to: 10_000, by: 500) { XCTAssertTrue(backup.needed(now, heard: 0)) }
        for now in stride(from: Int64(10_000), through: 17_000, by: 500) { XCTAssertTrue(backup.needed(now, heard: now / 2000 * 2000)) }
        XCTAssertFalse(backup.needed(18_000, heard: 18_000))
    }

    func testPlaybackMustProveItself() {
        let watch = PlayWatch()
        for now in stride(from: Int64(100_000), through: 110_000, by: 500) { XCTAssertFalse(watch.restart(now, expected: false, playedAt: 0)) }
        for now in stride(from: Int64(110_500), through: 115_000, by: 500) { XCTAssertFalse(watch.restart(now, expected: true, playedAt: 0)) }
        XCTAssertTrue(watch.restart(115_500, expected: true, playedAt: 0))
        XCTAssertFalse(watch.restart(116_000, expected: true, playedAt: 0), "not again at once")
        XCTAssertFalse(watch.failed(116_000))
        _ = watch.restart(126_000, expected: true, playedAt: 0)
        XCTAssertTrue(watch.failed(126_000))
        XCTAssertFalse(watch.restart(127_000, expected: true, playedAt: 126_900))
        XCTAssertFalse(watch.failed(127_000), "plays again")
    }

    func testSlowLineLeavesOutSound() throws {
        var now = try connect(1000)
        func sends() -> Bool { sender.sound(now, [level], Data([0, 1, 5])).opus != nil }
        let first = sender.sound(now, [level], Data([0, 1, 5]))
        XCTAssertNotNil(first.opus)
        XCTAssertTrue(asker.accepts(now, first))
        for _ in 0..<2 { now += 1000; XCTAssertTrue(sends()) }
        now += 1500
        XCTAssertEqual(.sound, sender.onAsk(now, try XCTUnwrap(asker.tick(now)))) // confirms only the first one
        XCTAssertFalse(sends(), "too far behind")
        now += 2000
        XCTAssertTrue(asker.accepts(now, sender.sound(now, [level], nil)), "all of it has arrived")
        XCTAssertEqual(.sound, sender.onAsk(now, try XCTUnwrap(asker.tick(now))))
        for _ in 0..<5 { XCTAssertTrue(sends()) }
        XCTAssertFalse(sends(), "no answer for a while")
    }

    func testBabyPhoneStartsAgain() throws {
        let now = try connect(1000)
        let fresh = BackupSender()
        let ask = try XCTUnwrap(asker.tick(now + 2000))
        XCTAssertEqual(.greeting, fresh.onAsk(now + 2000, ask))
        XCTAssertTrue(asker.accepts(now + 2100, fresh.greeting(ask)))
        XCTAssertEqual(.sound, fresh.onAsk(now + 2200, try XCTUnwrap(asker.tick(now + 2200))))
        XCTAssertTrue(asker.accepts(now + 2300, fresh.sound(now + 2300, [level], nil)))
    }

    func testLevelsKeepTheirDistance() {
        var last: Int64 = 0
        var now: Int64 = 10_000
        for i in 0..<20 {
            now += i % 2 == 0 ? 1300 : 700 // the network is not even
            for t in asker.levelTimes(now, count: 4) {
                if last > 0 { XCTAssertEqual(250, t - last) }
                last = t
            }
            XCTAssertLessThan(abs(now - last), 1000)
        }
        XCTAssertEqual(now + 60_000, asker.levelTimes(now + 60_000, count: 4).last, "a gap")
    }

    func testPackets() throws {
        let all = (0..<50).map { i in Data((0...i).map { UInt8($0) }) }
        XCTAssertEqual(all, OpusPackets.split(try XCTUnwrap(OpusPackets.join(all))))
        XCTAssertNil(OpusPackets.join([]))
        for bad in [[1], [0, 5, 1], [0, 0]] as [[UInt8]] { XCTAssertTrue(OpusPackets.split(Data(bad)).isEmpty) }
        XCTAssertTrue(OpusPackets.decode("no base64!").isEmpty)
        let large = try XCTUnwrap(OpusPackets.join(Array(repeating: Data(repeating: 1, count: 1275), count: 150)))
        XCTAssertLessThanOrEqual(large.count, 36_000, "fits into a message")
        let key = PairKeys(Data(repeating: 3, count: 32))
        let sealed = key.seal(BackupSender().sound(0, Array(repeating: level, count: 20), large), sender: .baby, topic: key.lanTopic)
        XCTAssertLessThan(Frame(t: "msg", topic: key.lanTopic, data: sealed).encode().utf8.count, 64 * 1024)
        let opened = try XCTUnwrap(key.open(sealed, sender: .baby, topic: key.lanTopic))
        XCTAssertEqual(large.base64EncodedString(), opened.opus)
        XCTAssertEqual(20, opened.live?.count)
    }

    func testSoundWithoutOpus() throws {
        // The same numbers as on Android.
        let encoder = Adpcm.Encoder()
        var hash = 0
        for f in 0..<3 {
            let packet = encoder.pack((0..<Adpcm.samples).map { Int16((f * 320 + $0) * 7919 % 20001 - 10000) })
            for b in packet { hash = (hash * 31 + Int(b)) % 1_000_000_007 }
        }
        XCTAssertEqual(150737887, hash)

        let all = tone(48_000)
        let e = Adpcm.Encoder()
        let packets = stride(from: 0, to: all.count, by: OpusPackets.frame).map { e.encode(Array(all[$0..<$0 + OpusPackets.frame])) }
        let message = sender.sound(0, [], OpusPackets.join(packets), adpcm: true)
        XCTAssertNil(message.opus)
        let d = Adpcm.Decoder()
        var heard: [Float] = []
        for p in OpusPackets.decode(try XCTUnwrap(message.adpcm)) { heard += try XCTUnwrap(d.decode(p)) }
        XCTAssertEqual(all.count, heard.count)
        let crossings = zip(heard, heard.dropFirst()).filter { $0.0 < 0 && $0.1 >= 0 }.count
        XCTAssertTrue((438...441).contains(crossings), "\(crossings) Hz")
        XCTAssertEqual(0.3, try XCTUnwrap(heard.dropFirst(4800).max()), accuracy: 0.03)
        XCTAssertNil(Adpcm.unpack(Data(count: 10)))
        var bad = Data(count: Adpcm.packet)
        bad[2] = 89
        XCTAssertNil(Adpcm.unpack(bad), "no such step")
    }

    private func tone(_ rate: Int) -> [Float] { (0..<rate).map { Float(sin(2 * Double.pi * 440 * Double($0) / Double(rate)) * 0.3) } }

    private func cut(_ samples: [Float], _ rate: Int) -> [[Float]] {
        var frames: [[Float]] = []
        let cutter = FrameCutter { frames.append($0) }
        for at in stride(from: 0, to: samples.count, by: rate / 100) {
            Array(samples[at..<min(samples.count, at + rate / 100)]).withUnsafeBufferPointer { cutter.onSamples($0, sampleRate: rate) }
        }
        return frames
    }

    private func crossings(_ s: [Float]) -> Int { zip(s, s.dropFirst()).filter { $0 < 0 && $1 >= 0 }.count }

    func testFramesOfAnyRate() {
        for rate in [48_000, 44_100, 16_000, 96_000] {
            let frames = cut(tone(rate), rate)
            XCTAssertTrue((49...50).contains(frames.count), "\(rate): \(frames.count)")
            XCTAssertTrue(frames.allSatisfy { $0.count == OpusPackets.frame })
            let all = frames.flatMap { $0 }
            XCTAssertTrue((428...441).contains(crossings(all)), "\(rate): \(crossings(all)) Hz")
            XCTAssertLessThan(zip(all, all.dropFirst()).map { abs($0 - $1) }.max() ?? 1, 0.02, "\(rate): no clicks")
        }
    }

    #if canImport(AVFoundation)
    /** With the codec of the system. */
    func testOpusCodec() throws {
        let encoder = try XCTUnwrap(OpusEncoder())
        let decoder = try XCTUnwrap(OpusDecoder())
        var packets: [Data] = []
        for frame in cut(tone(48_000) + tone(48_000), 48_000) { packets += try XCTUnwrap(encoder.encode(frame)) }
        XCTAssertGreaterThan(packets.count, 90)
        let size = packets.map { $0.count }.reduce(0, +)
        XCTAssertLessThan(size, 12_000, "about 24 kbit/s for two seconds")
        // Through the same way as between two phones.
        let arrived = OpusPackets.split(try XCTUnwrap(OpusPackets.join(packets)))
        var heard: [Float] = []
        for p in arrived { heard += try XCTUnwrap(decoder.decode(p)) }
        XCTAssertGreaterThan(heard.count, 85_000)
        let middle = Array(heard[30_000..<78_000])
        XCTAssertTrue((430...450).contains(crossings(middle)), "\(crossings(middle)) Hz")
        XCTAssertGreaterThan(middle.max() ?? 0, 0.15)
        _ = decoder.decode(Data([0xff, 1, 2])) // nonsense from the network must not crash
        XCTAssertNil(decoder.decode(Data()))
    }
    #endif

    func testWhoseFault() {
        XCTAssertEqual(.here, Fault.of(network: false, server: false, baby: false))
        XCTAssertEqual(.there, Fault.of(network: true, server: true, baby: false))
        XCTAssertEqual(.between, Fault.of(network: true, server: true, baby: true))
        XCTAssertEqual(.unknown, Fault.of(network: true, server: false, baby: false), "the server may be down")
    }

    func testReconnectsAreSpread() {
        let all = (0..<1000).map { _ in ServerClient.spread(ServerClient.longestPause) }
        XCTAssertTrue(all.allSatisfy { (7_500...15_000).contains($0) })
        XCTAssertGreaterThan(Set(all).count, 500)
    }
}
