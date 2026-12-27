import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/** Text message of the `file` channel. Everything binary between `file` and `done` belongs to the file. */
struct FileMessage: Codable, Equatable {
    var k = ""
    var id = ""
    var kind = ""
    var name = ""
    var size: Int64 = 0
    var ok = false

    /** A file begins. */
    static let file = "file"
    /** Answer: arrived and stored, or refused. */
    static let done = "done"
    static let sound = "sound"
    static let photo = "photo"
}

extension FileMessage {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(k: c.get(.k) ?? "", id: c.get(.id) ?? "", kind: c.get(.kind) ?? "", name: c.get(.name) ?? "", size: c.get(.size) ?? 0, ok: c.get(.ok) ?? false)
    }
}

/** Files are called by the SHA-256 of their content, so the same one never exists twice and damage is noticed. */
final class Blobs {
    let dir: URL
    private let files = FileManager.default

    init(dir: URL) {
        self.dir = dir
        try? files.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    static func isId(_ text: String) -> Bool {
        text.utf8.count == 64 && text.utf8.allSatisfy { ($0 >= 0x30 && $0 <= 0x39) || ($0 >= 0x61 && $0 <= 0x66) }
    }

    /** Only for a valid id. */
    func file(_ id: String) -> URL {
        precondition(Blobs.isId(id))
        return dir.appendingPathComponent(id)
    }

    func has(_ id: String) -> Bool {
        var isDir: ObjCBool = false
        return Blobs.isId(id) && files.fileExists(atPath: file(id).path, isDirectory: &isDir) && !isDir.boolValue
    }

    func delete(_ id: String) {
        if Blobs.isId(id) { try? files.removeItem(at: file(id)) }
    }

    func size(_ id: String) -> Int64 {
        guard has(id), let n = (try? files.attributesOfItem(atPath: file(id).path))?[.size] as? NSNumber else { return 0 }
        return n.int64Value
    }

    /** Nil if it is empty or larger than `limit`. */
    func add(_ data: Data, limit: Int64) -> String? {
        if data.isEmpty || Int64(data.count) > limit { return nil }
        let id = Crypto.sha256(data).hex
        if has(id) { return id }
        return (try? data.write(to: file(id), options: .atomic)) != nil ? id : nil
    }

    /** Nil if it is larger than `limit` or cannot be read. */
    func add(from url: URL, limit: Int64) -> String? {
        guard let n = (try? files.attributesOfItem(atPath: url.path))?[.size] as? NSNumber, n.int64Value <= limit, n.int64Value > 0,
              let data = try? Data(contentsOf: url, options: .mappedIfSafe) else { return nil }
        return add(data, limit: limit)
    }

    /** Removes everything else, also what an interrupted transfer has left. */
    func keepOnly(_ ids: Set<String>) {
        for name in (try? files.contentsOfDirectory(atPath: dir.path)) ?? [] where !ids.contains(name) {
            try? files.removeItem(at: dir.appendingPathComponent(name))
        }
    }

    func part() -> URL { dir.appendingPathComponent("part-" + Crypto.randomId() + ".part") }

    var free: Int64 {
        ((try? files.attributesOfFileSystem(forPath: dir.path))?[.systemFreeSize] as? NSNumber)?.int64Value ?? 0
    }
}

/**
 * Receives one file at a time. Not thread safe.
 * `accept`: whether this file is wanted at all. `done`: it is stored.
 */
final class FileReceiver {
    private static let reserve: Int64 = 200_000_000

    private let blobs: Blobs
    private let answer: (FileMessage) -> Void
    private let accept: (FileMessage) -> Bool
    private let done: (FileMessage) -> Void
    private var current: FileMessage?
    private var file: URL?
    private var out: FileHandle?
    private var digest = SHA256()
    private var size: Int64 = 0

    init(blobs: Blobs, answer: @escaping (FileMessage) -> Void, accept: @escaping (FileMessage) -> Bool, done: @escaping (FileMessage) -> Void) {
        self.blobs = blobs
        self.answer = answer
        self.accept = accept
        self.done = done
    }

    func onMessage(_ message: FileMessage) {
        if message.k != FileMessage.file { return }
        close()
        var m = message
        m.name = String(String(m.name.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) })
            .trimmingCharacters(in: .whitespaces).prefix(80))
        if !Blobs.isId(m.id) || m.size <= 0 || !accept(m) { return refuse(m) }
        if blobs.has(m.id) { return finish(m) }
        if blobs.free < m.size + FileReceiver.reserve { return refuse(m) }
        let part = blobs.part()
        guard FileManager.default.createFile(atPath: part.path, contents: nil), let handle = try? FileHandle(forWritingTo: part) else { return refuse(m) }
        file = part
        out = handle
        current = m
        size = 0
        digest = SHA256()
    }

    func onData(_ data: Data) {
        guard let m = current, let out = out, let file = file else { return } // the rest of a refused file
        size += Int64(data.count)
        if size > m.size || (try? out.write(contentsOf: data)) == nil {
            close()
            return refuse(m)
        }
        digest.update(data: data)
        if size < m.size { return }
        try? out.close()
        self.out = nil
        let ok = Data(digest.finalize()).hex == m.id && (try? FileManager.default.moveItem(at: file, to: blobs.file(m.id))) != nil
        close()
        if ok { finish(m) } else { refuse(m) }
    }

    private func refuse(_ m: FileMessage) { answer(FileMessage(k: FileMessage.done, id: m.id, ok: false)) }

    private func finish(_ m: FileMessage) {
        done(m)
        answer(FileMessage(k: FileMessage.done, id: m.id, ok: true))
    }

    /** The connection has ended, or another file begins. */
    func close() {
        current = nil
        try? out?.close()
        out = nil
        if let f = file { try? FileManager.default.removeItem(at: f) }
        file = nil
    }
}
