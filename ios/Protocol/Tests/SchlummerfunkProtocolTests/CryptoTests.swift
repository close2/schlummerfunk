import Foundation
import XCTest
@testable import SchlummerfunkProtocol

final class CryptoTests: XCTestCase {
    private let key = Data((0..<32).map { UInt8($0) })

    /** RFC 5869, test case 3 (empty salt and info), first block. */
    func testHkdfMatchesRfc() {
        XCTAssertEqual("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d", Crypto.hkdf(Data(repeating: 0x0b, count: 22), "").hex)
    }

    func testPbkdf2MatchesKnownAnswers() {
        let p = Data("password".utf8), s = Data("salt".utf8)
        XCTAssertEqual("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b", Crypto.pbkdf2(password: p, salt: s, rounds: 1, size: 32).hex)
        XCTAssertEqual("ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43", Crypto.pbkdf2(password: p, salt: s, rounds: 2, size: 32).hex)
        XCTAssertEqual("c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a", Crypto.pbkdf2(password: p, salt: s, rounds: 4096, size: 32).hex)
        XCTAssertEqual("c5e478d5", Crypto.pbkdf2(password: p, salt: s, rounds: 4096, size: 4).hex)
    }

    /** The file that the Android app has written and checks, too. */
    func testVectorsOfTheAndroidApp() throws {
        let text = try String(contentsOf: sharedProtocolFolder.appendingPathComponent("vectors.json"), encoding: .utf8)
        let v = try XCTUnwrap(Http.json(text))
        let envelope = try XCTUnwrap(v["envelope"] as? [String: Any])
        XCTAssertEqual(v.text("pairKey"), key.base64)
        let keys = PairKeys(key)
        XCTAssertEqual(v.text("serverTopic"), keys.serverTopic)
        XCTAssertEqual(v.text("lanTopic"), keys.lanTopic)
        XCTAssertEqual(v.text("babyToParent"), Crypto.hkdf(key, "sf1 baby-to-parent").base64)
        XCTAssertEqual(v.text("parentToBaby"), Crypto.hkdf(key, "sf1 parent-to-baby").base64)
        let nonce = try XCTUnwrap(Data(base64Lenient: envelope.text("nonce") ?? ""))
        let plain = try XCTUnwrap(envelope.text("plaintext"))
        let sealed = Crypto.seal(Crypto.hkdf(key, "sf1 baby-to-parent"), Data(plain.utf8), aad: keys.serverTopic, nonce: nonce)
        XCTAssertEqual(envelope.text("sealed"), sealed)
        let signal = try XCTUnwrap(keys.open(sealed, sender: .baby, topic: keys.serverTopic))
        XCTAssertEqual("0011223344556677", signal.sid)
        XCTAssertEqual(Signal(k: "bye", v: 1, min: 1, sid: "0011223344556677", n: 1), signal)
    }

    func testEnvelopeRejectsEverythingElse() throws {
        let keys = PairKeys(key)
        let sealed = keys.seal(Signal(k: "hello", sid: "a"), sender: .parent, topic: keys.lanTopic)
        XCTAssertEqual("a", keys.open(sealed, sender: .parent, topic: keys.lanTopic)?.sid)
        XCTAssertNil(keys.open(sealed, sender: .baby, topic: keys.lanTopic), "reflected")
        XCTAssertNil(keys.open(sealed, sender: .parent, topic: keys.serverTopic), "other topic")
        XCTAssertNil(PairKeys(Data(count: 32)).open(sealed, sender: .parent, topic: keys.lanTopic), "other key")
        var flipped = try XCTUnwrap(Data(base64Lenient: sealed))
        flipped[20] = flipped[20] &+ 1
        XCTAssertNil(keys.open(flipped.base64, sender: .parent, topic: keys.lanTopic), "changed")
        for bad in ["", "x", "????", "AAAA"] { XCTAssertNil(keys.open(bad, sender: .parent, topic: keys.lanTopic)) }
    }

    func testPairingGivesBothTheSameKey() throws {
        let secret = Crypto.randomBytes(32)
        let baby = PairingExchange(secret: secret), parent = PairingExchange(secret: secret)
        let key = try XCTUnwrap(baby.pairKey(parent.publicKey))
        XCTAssertEqual(32, key.count)
        XCTAssertEqual(key, parent.pairKey(baby.publicKey))
        XCTAssertNotEqual(key, PairingExchange(secret: Data(count: 32)).pairKey(parent.publicKey))
        XCTAssertNil(baby.pairKey("bm90IGEga2V5"))
        XCTAssertNil(baby.pairKey("%%%"))
    }

    /** A key in the form that Java writes. */
    func testKeysOfAndroidAreUnderstood() throws {
        // SubjectPublicKeyInfo of the P-256 base point: 26 bytes of header, then 04 || x || y.
        let g = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEaxfR8uEsQkf4vOblY6RA8ncDfYEt6zOg9KE5RdiYwpZP40Li/hp/m47n60p8D54WK84zV2sxXs7LtkBoN79R9Q=="
        let pair = PairingExchange(secret: Data(count: 32))
        XCTAssertNotNil(pair.pairKey(g))
        let own = try XCTUnwrap(Data(base64Lenient: pair.publicKey))
        XCTAssertEqual(91, own.count)
        XCTAssertEqual(try XCTUnwrap(Data(base64Lenient: g)).prefix(27), own.prefix(27))
        // Not on the curve.
        var bad = try XCTUnwrap(Data(base64Lenient: g))
        bad[90] ^= 1
        XCTAssertNil(pair.pairKey(bad.base64))
    }

    func testComparisonCodeShowsWhoIsInBetween() {
        let secret = Crypto.randomBytes(32)
        let baby = PairingExchange(secret: secret), parent = PairingExchange(secret: secret), stranger = PairingExchange(secret: secret)
        let code = comparisonCode(secret: secret, babyFingerprint: fingerprint(baby.publicKey), parentPublicKey: parent.publicKey)
        XCTAssertNotNil(code.range(of: "^[0-9]{3} [0-9]{3}$", options: .regularExpression), code)
        XCTAssertEqual(code, comparisonCode(secret: secret, babyFingerprint: fingerprint(baby.publicKey), parentPublicKey: parent.publicKey))
        XCTAssertNotEqual(code, comparisonCode(secret: secret, babyFingerprint: fingerprint(baby.publicKey), parentPublicKey: stranger.publicKey))
        XCTAssertNotEqual(fingerprint(baby.publicKey), fingerprint(stranger.publicKey))
        // base64url of the well known SHA-256 of "abc".
        XCTAssertEqual("ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0", fingerprint("abc"))
    }

    func testInviteSurvivesTheQrCode() {
        let invite = Invite.create(name: "Bär & Söhne", server: "wss://schlummerfunk.hexe.monster", relayKey: "key", lan: ["192.0.2.7:47113"], nowSeconds: 1000)
        XCTAssertEqual(invite, Invite.decode(" " + invite.encode() + "\n"))
        XCTAssertEqual(1300, invite.exp)
        XCTAssertNil(Invite.decode("https://example.com"))
        XCTAssertNil(Invite.decode("schlummerfunk://pair?d=AAAA"))
        var other = invite
        other.server = "ws://example.com"
        XCTAssertNil(Invite.decode(other.encode()), "no encryption")
        other = invite
        other.s = "AAAA"
        XCTAssertNil(Invite.decode(other.encode()), "short secret")
    }

    /** A code as the Android app shows it: defaults are left out there. */
    func testInviteOfAndroid() throws {
        let json = #"{"v":1,"s":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8","exp":1300,"name":"Pixel","server":"wss://schlummerfunk.hexe.monster","pk":"abc"}"#
        let invite = try XCTUnwrap(Invite.decode(Invite.prefix + Data(json.utf8).base64Url))
        XCTAssertEqual(key, invite.secret)
        XCTAssertEqual([], invite.lan)
        XCTAssertNil(invite.relayKey)
        XCTAssertEqual("abc", invite.pk)
    }

    func testUnknownFieldsAndKindsAreIgnored() {
        XCTAssertEqual("future", Wire.decode(Signal.self, #"{"k":"future","new":{"a":[1]}}"#)?.k)
        XCTAssertNil(Wire.decode(Signal.self, "[]"))
        XCTAssertTrue(Signal(v: 5, min: 1).compatible)
        XCTAssertFalse(Signal(v: 5, min: 2).compatible)
        // What the Android app sends: only what differs from the default.
        let want = Wire.decode(Ctl.self, #"{"k":"want","want":{"video":true}}"#)?.want
        XCTAssertEqual(Want(video: true, motion: false, motionLevel: 2, torch: false, boost: false, camera: "back"), want)
        let level = Wire.decode(Live.self, #"{"k":"lvl","db":-42.5,"snd":"cry"}"#)
        XCTAssertEqual(-42.5, level?.db)
        XCTAssertNil(level?.oth)
        XCTAssertFalse(Wire.encode(Live(k: Live.level, db: -42.5)).contains("oth"))
        XCTAssertFalse(Wire.encode(Signal(k: "offer", sdp: "a=b/c")).contains("\\/"))
        XCTAssertEqual("wss://b", Frame.decode(#"{"t":"welcome","v":1,"others":["wss://b"]}"#)?.others?.first)
    }

    func testHostPort() {
        XCTAssertEqual(47113, parseHostPort("192.0.2.7:47113")?.port)
        XCTAssertEqual(1, parseHostPort("[2001:db8::1]:1")?.port)
        XCTAssertEqual("[2001:db8::1]:1", parseHostPort("[2001:db8::1]:1")?.description)
        XCTAssertEqual("192.0.2.7:47113", parseHostPort("192.0.2.7:47113")?.description)
        for bad in ["example.com:80", "192.0.2.7", "192.0.2.7:0", ":1", "", "999.0.2.7:1", "[zz::1]:1"] { XCTAssertNil(parseHostPort(bad), bad) }
    }

    func testServerUrls() {
        for good in ["", "wss://schlummerfunk.hexe.monster", "wss://example.org:8443/x", "ws://127.0.0.1:8080", "ws://localhost:1"] { XCTAssertTrue(isServerUrl(good), good) }
        for bad in ["ws://example.org", "https://example.org", "wss://", "wss://user@example.org", "example.org", "wss://exa mple.org"] { XCTAssertFalse(isServerUrl(bad), bad) }
    }

    func testBase64() {
        XCTAssertEqual(Data([0xfb, 0xff]), Data(base64Url: "-_8"))
        XCTAssertEqual("-_8", Data([0xfb, 0xff]).base64Url)
        XCTAssertEqual(Data([0xfb, 0xff]), Data(base64Lenient: "+/8="))
        XCTAssertEqual(Data([0xfb, 0xff]), Data(base64Lenient: "+/8"))
        XCTAssertNil(Data(base64Lenient: "-_8"))
        XCTAssertNil(Data(base64Url: "+/8"))
        XCTAssertEqual("00ff10", Data([0, 255, 16]).hex)
    }
}
