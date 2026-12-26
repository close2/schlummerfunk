import Foundation

/** Content of the QR code. */
struct Invite: Codable, Equatable {
    var v = 0
    var s = ""
    var exp: Int64 = 0
    var name = ""
    var server = ""
    var relayKey: String?
    var lan: [String] = []
    /** `fingerprint` of the baby phone's public key, so that nobody else can answer in its place. */
    var pk = ""

    var secret: Data { Data(base64Url: s) ?? Data() }

    func encode(prefix: String = Invite.prefix) -> String { prefix + Data(Wire.encode(self).utf8).base64Url }

    static let prefix = "schlummerfunk://pair?d="
    /** Shown by a browser that wants to watch: `pk` is its own key, and the baby phone scans the code. */
    static let watch = "schlummerfunk://watch?d="
    static let lifetimeSeconds: Int64 = 300

    static func create(name: String, server: String, relayKey: String?, lan: [String], nowSeconds: Int64) -> Invite {
        Invite(v: PROTOCOL_VERSION, s: Crypto.randomBytes(32).base64Url, exp: nowSeconds + lifetimeSeconds, name: name, server: server,
            relayKey: relayKey, lan: lan)
    }

    static func decode(_ text: String, prefix: String = Invite.prefix) -> Invite? {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard t.hasPrefix(prefix), t.count < 8192, let data = Data(base64Url: String(t.dropFirst(prefix.count))),
              let json = String(data: data, encoding: .utf8), let invite = Wire.decode(Invite.self, json),
              invite.v >= 1, invite.secret.count == 32, isServerUrl(invite.server) else { return nil }
        return invite
    }
}

extension Invite {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(v: c.get(.v) ?? 0, s: c.get(.s) ?? "", exp: c.get(.exp) ?? 0, name: c.get(.name) ?? "", server: c.get(.server) ?? "",
            relayKey: c.get(.relayKey), lan: c.get(.lan) ?? [], pk: c.get(.pk) ?? "")
    }
}

/** Only encrypted connections, except to the phone itself for tests. Empty means "no server". */
func isServerUrl(_ url: String) -> Bool {
    if url.isEmpty { return true }
    guard url.rangeOfCharacter(from: .whitespacesAndNewlines) == nil, let c = URLComponents(string: url), let host = c.host, !host.isEmpty,
          c.user == nil, c.password == nil else { return false }
    return c.scheme == "wss" || (c.scheme == "ws" && (host == "127.0.0.1" || host == "localhost"))
}

func fingerprint(_ publicKey: String) -> String { Crypto.sha256(Data(publicKey.utf8)).base64Url }

/**
 * Six digits that both phones show. They differ if somebody with a photo of the code has put themselves in between.
 * Slow on purpose: nobody can try enough keys to hit the same digits while the parents are waiting.
 */
func comparisonCode(secret: Data, babyFingerprint: String, parentPublicKey: String) -> String {
    let b = Crypto.pbkdf2(password: Data((babyFingerprint + parentPublicKey).utf8), salt: secret, rounds: 20_000, size: 4)
    let n = b.reduce(UInt64(0)) { ($0 << 8) | UInt64($1) } % 1_000_000
    return String(format: "%03d %03d", Int(n / 1000), Int(n % 1000))
}

/** One side of the key exchange. Both sides end up with the same pair key. */
struct PairingExchange {
    private let secret: Data
    private let own = KeyPair()

    init(secret: Data) { self.secret = secret }

    var publicKey: String { own.publicKey }

    func pairKey(_ peerPublicKey: String) -> Data? {
        own.agree(peerPublicKey).map { Crypto.hkdf($0 + secret, "sf1 pair-key") }
    }
}

/** A literal address with a port. */
struct HostPort: Hashable, Codable, CustomStringConvertible {
    let host: String
    let port: Int

    var description: String { host.contains(":") ? "[\(host)]:\(port)" : "\(host):\(port)" }
}

/** "192.0.2.7:47113" or "[2001:db8::1]:47113". Only literal addresses, so that a QR code cannot cause DNS lookups. */
func parseHostPort(_ text: String) -> HostPort? {
    guard let colon = text.lastIndex(of: ":"), let port = Int(text[text.index(after: colon)...]), (1...65535).contains(port) else { return nil }
    var host = String(text[..<colon])
    if host.hasPrefix("[") { host.removeFirst() }
    if host.hasSuffix("]") { host.removeLast() }
    if host.contains(":") {
        let address = host.split(separator: "%", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
        var a = in6_addr()
        guard inet_pton(AF_INET6, address, &a) == 1,
              host.unicodeScalars.allSatisfy({ $0.isASCII && (CharacterSet.alphanumerics.contains($0) || ":.%".unicodeScalars.contains($0)) }) else { return nil }
    } else {
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4, parts.allSatisfy({ p in (1...3).contains(p.count) && p.allSatisfy { $0.isASCII && $0.isNumber } && Int(p)! <= 255 }) else { return nil }
    }
    return HostPort(host: host, port: port)
}
