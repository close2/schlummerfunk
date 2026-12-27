import Foundation
import XCTest
@testable import SchlummerfunkProtocol

final class ReachTests: XCTestCase {
    /** Attempts within a time, one look per second. */
    private func run(_ e: Escalation, _ from: Int, _ to: Int, _ delay: Int, _ repeatS: Int, _ active: (Int) -> Bool) -> [[Int]] {
        (from..<to).compactMap { s in e.update(Int64(s) * 1000, active: active(s), delayMs: Int64(delay) * 1000, repeatMs: Int64(repeatS) * 1000).map { [s, $0] } }
    }

    func testWritesOnlyIfNobodyReacts() {
        XCTAssertEqual([], run(Escalation(), 1, 170, 180, 300) { _ in true })
        XCTAssertEqual([[181, 0], [481, 1], [781, 2]], run(Escalation(), 1, 1000, 180, 300) { _ in true })
        let e = Escalation()
        _ = run(e, 1, 100, 180, 300) { _ in true }
        e.confirm()
        XCTAssertEqual([], run(e, 100, 2000, 180, 300) { _ in true }, "silenced")
        // After a quiet minute it is a new problem.
        XCTAssertEqual([[2280, 0]], run(e, 2000, 2400, 180, 300) { $0 > 2099 })
    }

    func testShortPausesDoNotMatterButTheProblemMayEnd() {
        let short = run(Escalation(), 1, 400, 180, 300) { $0 % 40 < 20 }
        XCTAssertEqual(1, short.count); XCTAssertTrue((181...201).contains(short.first?[0] ?? 0))
        XCTAssertEqual([], run(Escalation(), 1, 1000, 180, 300) { $0 < 150 }, "over in time")
        XCTAssertEqual([], run(Escalation(), 1, 1000, 180, 300) { $0 < 179 }, "never while it is over")
    }

    func testARestlessNightIsNotAMessageEveryMinute() {
        // Ten seconds of crying every two minutes, without delay: a pause of five minutes in between.
        let calls = run(Escalation(), 1, 3600, 0, 300) { $0 % 120 < 10 }.map { $0[0] }
        XCTAssertTrue(zip(calls, calls.dropFirst()).allSatisfy { $1 - $0 >= 300 })
        XCTAssertTrue((8...12).contains(calls.count), "\(calls)")
        // Something that never ends becomes rare.
        XCTAssertTrue(run(Escalation(), 1, 8 * 3600, 0, 300) { _ in true }.count < 25)
    }

    func testFailedDeliveryIsRepeatedSoon() {
        let e = Escalation()
        XCTAssertEqual(0, e.update(1000, active: true, delayMs: 0, repeatMs: 300_000))
        e.failed(1000)
        XCTAssertNil(e.update(60_000, active: true, delayMs: 0, repeatMs: 300_000))
        XCTAssertEqual(1, e.update(61_000, active: true, delayMs: 0, repeatMs: 300_000))
    }

    func testNumbersAndLinks() {
        for n in ["+43 660 1234567", "0660/123 45 67", "(0043) 1-234567"] { XCTAssertTrue(isPhoneNumber(n), n) }
        for n in ["112", "911", "", "12345", "0660abc123", "00+436601234", "*21*0660123456#", "1234567890123456"] { XCTAssertFalse(isPhoneNumber(n), n) }
        XCTAssertEqual("https://open.spotify.com/track/x?si=1", findWebLink("Hör mal: https://open.spotify.com/track/x?si=1 toll"))
        for l in ["http://a.b/", "file:///etc", "intent://x", "https://", "https://a@b.c/", "javascript:alert(1)"] { XCTAssertFalse(isWebLink(l), l) }
        XCTAssertTrue(isWebLink("https://example.org/a?b=c"))
    }

    func testMatrixServers() {
        for u in ["https://matrix.example.org", "https://matrix.example.org:8448/subpath"] { XCTAssertTrue(Matrix.isHomeserverUrl(u), u) }
        for u in ["http://matrix.example.org", "https://user:pw@matrix.example.org", "https://matrix.example.org?x=1", "https://matrix.example.org#f"] {
            XCTAssertFalse(Matrix.isHomeserverUrl(u), u)
        }
    }

    func testFiles() throws {
        let root = temporaryFolder()
        defer { try? FileManager.default.removeItem(at: root) }
        let from = Blobs(dir: root.appendingPathComponent("a")), to = Blobs(dir: root.appendingPathComponent("b"))
        var random = Seeded(1)
        let content = Data((0..<100_000).map { _ in UInt8.random(in: 0...255, using: &random) })
        let id = try XCTUnwrap(from.add(content, limit: 1_000_000))
        XCTAssertEqual(Crypto.sha256(content).hex, id)
        XCTAssertEqual(100_000, from.size(id))
        XCTAssertNil(from.add(content, limit: 99_999), "too large")
        XCTAssertEqual(id, from.add(from: from.file(id), limit: 1_000_000))
        var answers: [FileMessage] = [], stored: [String] = []
        let receiver = FileReceiver(blobs: to, answer: { answers.append($0) }, accept: { $0.kind == FileMessage.sound && $0.size < 1_000_000 }, done: { stored.append($0.name) })
        let begin = FileMessage(k: FileMessage.file, id: id, kind: FileMessage.sound, name: "  Lied\n.mp3 ", size: Int64(content.count))
        func send(_ m: FileMessage, _ bytes: Data) {
            receiver.onMessage(m)
            for at in stride(from: 0, to: bytes.count, by: 16_000) { receiver.onData(bytes.subdata(in: at..<min(at + 16_000, bytes.count))) }
        }
        var damaged = content
        damaged[50_000] = damaged[50_000] &+ 1
        send(begin, damaged)
        XCTAssertFalse(answers.removeLast().ok, "damaged"); XCTAssertFalse(to.has(id))
        var other = begin
        other.kind = "app"
        send(other, content); XCTAssertFalse(answers.removeLast().ok)
        other = begin
        other.id = "../../x"
        send(other, content); XCTAssertFalse(answers.removeLast().ok)
        other = begin
        other.size = 50_000
        send(other, content); XCTAssertFalse(answers.removeLast().ok)
        XCTAssertTrue(stored.isEmpty)

        receiver.onMessage(begin); receiver.onData(content.prefix(1000)); receiver.close() // interrupted
        send(begin, content)
        XCTAssertTrue(answers.removeLast().ok); XCTAssertEqual(["Lied.mp3"], stored)
        XCTAssertEqual(content, try Data(contentsOf: to.file(id)))
        receiver.onMessage(begin); XCTAssertTrue(answers.removeLast().ok, "known already")
        XCTAssertEqual(1, try FileManager.default.contentsOfDirectory(atPath: to.dir.path).count, "nothing is left over")
        to.keepOnly([]); XCTAssertFalse(to.has(id))
    }

    func testTelegramChats() throws {
        func message(_ id: Int, _ name: String, _ text: String) -> String {
            #"{"update_id":1,"message":{"message_id":1,"from":{"id":\#(id)},"chat":{"id":\#(id),"first_name":"\#(name)","type":"private"},"text":"\#(text)"}}"#
        }
        let group = #"{"update_id":2,"my_chat_member":{"chat":{"id":-100,"title":"Family","type":"group"},"from":{"id":1}}}"#
        let chats = try XCTUnwrap(Telegram.parse(#"{"ok":true,"result":[\#(message(1, "Ann", "/start abc")),\#(message(1, "Ann", "hello")),\#(message(2, "Bob", "/start xyz")),\#(group)]}"#, code: "abc"))
        XCTAssertEqual(["-100", "2", "1"], chats.map { $0.id })
        XCTAssertEqual("Family", chats[0].name)
        XCTAssertEqual(["1"], chats.filter { $0.mine }.map { $0.id })
        XCTAssertEqual([], Telegram.parse(#"{"ok":true,"result":[]}"#, code: "abc"))
        XCTAssertNil(Telegram.parse("nonsense", code: "abc"))
        XCTAssertTrue(Telegram.isToken("123456:ABC-DEF1234ghIkl-zyx57W2v1u123ew11"))
        XCTAssertFalse(Telegram.isToken("@my_bot"))
        XCTAssertNotNil(Telegram.code.range(of: "^[A-Za-z0-9_-]{1,64}$", options: .regularExpression))
        XCTAssertEqual("https://api.telegram.org/bot123456:ABC-DEF1234ghIkl-zyx57W2v1u123ew11/getMe", Telegram.url("123456:ABC-DEF1234ghIkl-zyx57W2v1u123ew11", "getMe"))
    }

    func testMatrixIds() {
        for good in ["@ann:matrix.org", "@a.b=c:example.org:8448"] { XCTAssertTrue(Matrix.isId(good), good) }
        for bad in ["ann", "@ann", "ann@matrix.org", "@ann:evil.org/path", "@a b:matrix.org", "#room:matrix.org"] { XCTAssertFalse(Matrix.isId(bad), bad) }
        XCTAssertEqual("https://matrix.to/#/%21abc%3Amatrix.org", Matrix.roomLink("!abc:matrix.org"))
    }

    func testWhatsApp() throws {
        XCTAssertTrue(WhatsApp.isNumber("+43 660 1234567")); XCTAssertFalse(WhatsApp.isNumber("0660 1234567"))
        XCTAssertTrue(WhatsApp.isTemplate("baby_alert:en_US") && WhatsApp.isTemplate("baby")); XCTAssertFalse(WhatsApp.isTemplate("Baby alert"))
        XCTAssertEqual("https://api.callmebot.com/whatsapp.php?phone=%2B436601234567&text=Mia%20%26%20Tom&apikey=12", WhatsApp.callMeBotUrl(to: "+43 660 1234567", key: "12", text: "Mia & Tom"))
        // Real answers of CallMeBot.
        XCTAssertFalse(WhatsApp.accepted(status: 203, answer: "<p>Message to: +1<p>Text to send: Test<p><b>APIKey is invalid.</b>"))
        XCTAssertFalse(WhatsApp.accepted(status: 201, answer: "ERROR: phone parameter is <b>missing</b>"))
        XCTAssertTrue(WhatsApp.accepted(status: 200, answer: "Message queued."))
        let m = try XCTUnwrap(Http.json(WhatsApp.metaMessage(to: "+43 660 1234567", template: "baby:de", text: "Mia\n  is loud")))
        XCTAssertEqual("436601234567", m.text("to"))
        let template = try XCTUnwrap(m["template"] as? [String: Any])
        XCTAssertEqual("baby", template.text("name"))
        XCTAssertEqual("de", (template["language"] as? [String: Any])?.text("code"))
        let parameters = ((template["components"] as? [[String: Any]])?.first?["parameters"] as? [[String: Any]])
        XCTAssertEqual("Mia is loud", parameters?.first?.text("text"))
        XCTAssertEqual("en", ((try XCTUnwrap(Http.json(WhatsApp.metaMessage(to: "+1", template: "baby", text: "x")))["template"] as? [String: Any])?["language"] as? [String: Any])?.text("code"))
    }
}
