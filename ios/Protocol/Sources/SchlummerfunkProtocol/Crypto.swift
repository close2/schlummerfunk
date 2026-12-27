import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

enum Role: String, Codable, CaseIterable {
    case baby, parent

    var wire: String { rawValue }
    var other: Role { self == .baby ? .parent : .baby }
}

extension Data {
    var base64: String { base64EncodedString() }
    var base64Url: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
    var hex: String { map { String(format: "%02x", $0) }.joined() }

    /** Standard alphabet, padding optional. Nil for anything else. */
    init?(base64Lenient text: String) {
        guard text.utf8.allSatisfy({ c in
            (c >= 0x41 && c <= 0x5a) || (c >= 0x61 && c <= 0x7a) || (c >= 0x30 && c <= 0x39) || c == 0x2b || c == 0x2f || c == 0x3d
        }) else { return nil }
        var t = text
        while t.hasSuffix("=") { t.removeLast() }
        if t.count % 4 == 1 { return nil }
        t += String(repeating: "=", count: (4 - t.count % 4) % 4)
        self.init(base64Encoded: t)
    }

    init?(base64Url text: String) {
        if text.contains("+") || text.contains("/") { return nil }
        self.init(base64Lenient: text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/"))
    }
}

enum Crypto {
    static func randomBytes(_ size: Int) -> Data {
        var g = SystemRandomNumberGenerator()
        return Data((0..<size).map { _ in UInt8.random(in: 0...255, using: &g) })
    }

    static func randomId() -> String { randomBytes(8).hex }

    static func sha256(_ data: Data) -> Data { Data(SHA256.hash(data: data)) }

    static func hmac(_ key: Data, _ data: Data) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: data, using: SymmetricKey(data: key)))
    }

    /** HKDF-SHA256 with an empty salt and one block of output. */
    static func hkdf(_ key: Data, _ info: String) -> Data {
        let prk = hmac(Data(count: 32), key)
        return hmac(prk, Data(info.utf8) + [1])
    }

    /** PBKDF2-HMAC-SHA256. */
    static func pbkdf2(password: Data, salt: Data, rounds: Int, size: Int) -> Data {
        let key = SymmetricKey(data: password)
        var out = Data()
        var block: UInt32 = 1
        while out.count < size {
            var u = Data(HMAC<SHA256>.authenticationCode(for: salt + withUnsafeBytes(of: block.bigEndian) { Data($0) }, using: key))
            var t = [UInt8](u)
            if rounds > 1 {
                for _ in 1..<rounds {
                    u = Data(HMAC<SHA256>.authenticationCode(for: u, using: key))
                    let bytes = [UInt8](u)
                    for i in 0..<t.count { t[i] ^= bytes[i] }
                }
            }
            out.append(contentsOf: t)
            block += 1
        }
        return out.prefix(size)
    }

    static func seal(_ key: Data, _ plain: Data, aad: String, nonce: Data = randomBytes(12)) -> String {
        guard let n = try? AES.GCM.Nonce(data: nonce),
              let box = try? AES.GCM.seal(plain, using: SymmetricKey(data: key), nonce: n, authenticating: Data(aad.utf8)) else { return "" }
        return (nonce + box.ciphertext + box.tag).base64
    }

    /** Nil for anything that was not sealed with this key and topic. */
    static func open(_ key: Data, _ data: String, aad: String) -> Data? {
        guard let bytes = Data(base64Lenient: data), bytes.count >= 28 else { return nil }
        let b = [UInt8](bytes)
        guard let nonce = try? AES.GCM.Nonce(data: Data(b[0..<12])),
              let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: Data(b[12..<(b.count - 16)]), tag: Data(b[(b.count - 16)...])) else { return nil }
        return try? AES.GCM.open(box, using: SymmetricKey(data: key), authenticating: Data(aad.utf8))
    }
}

/** An ephemeral P-256 key. The public half travels as base64 of its X.509 SubjectPublicKeyInfo. */
struct KeyPair {
    private let own = P256.KeyAgreement.PrivateKey()

    var publicKey: String { own.publicKey.derRepresentation.base64 }

    /** Nil if `peer` is not a valid P-256 key. */
    func agree(_ peer: String) -> Data? {
        guard let der = Data(base64Lenient: peer),
              let key = try? P256.KeyAgreement.PublicKey(derRepresentation: der),
              let secret = try? own.sharedSecretFromKeyAgreement(with: key) else { return nil }
        return secret.withUnsafeBytes { Data($0) }
    }
}

/** Everything that is derived from a pair key (or from the one-time secret of a pairing code). */
struct PairKeys {
    let serverTopic: String
    let lanTopic: String
    private let fromBaby: Data
    private let fromParent: Data

    init(_ key: Data) {
        serverTopic = Crypto.hkdf(key, "sf1 server-topic").prefix(16).hex
        lanTopic = Crypto.hkdf(key, "sf1 lan-topic").prefix(16).hex
        fromBaby = Crypto.hkdf(key, "sf1 baby-to-parent")
        fromParent = Crypto.hkdf(key, "sf1 parent-to-baby")
    }

    private func key(of sender: Role) -> Data { sender == .baby ? fromBaby : fromParent }

    func seal(_ signal: Signal, sender: Role, topic: String) -> String {
        Crypto.seal(key(of: sender), Data(Wire.encode(signal).utf8), aad: topic)
    }

    func open(_ data: String, sender: Role, topic: String) -> Signal? {
        guard let plain = Crypto.open(key(of: sender), data, aad: topic), let text = String(data: plain, encoding: .utf8) else { return nil }
        return Wire.decode(Signal.self, text)
    }
}
