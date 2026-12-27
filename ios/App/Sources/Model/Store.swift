import Foundation
import Security
import UIKit

/** Settings and pair keys, encrypted with a key that only exists in the keychain of this phone. */
final class Store {
    private let file: URL
    private let account: String

    /** The file exists but its key does not work. Then nobody knows whether monitoring was running. */
    private(set) var unreadable = false
    private(set) var data = Stored()
    /** The latest change exists only in memory. */
    private var failed = false

    init(name: String = "store.bin") {
        file = Store.folder.appendingPathComponent(name)
        account = name
        data = read()
        if data.settings.deviceName.isEmpty { data.settings.deviceName = UIDevice.current.name }
    }

    /** Not in the documents: nobody should see or share these files. */
    static let folder: URL = {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first ?? FileManager.default.temporaryDirectory
        let dir = base.appendingPathComponent("schlummerfunk", isDirectory: true)
        // Readable while the phone is locked: the night goes on behind the lock screen.
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true,
            attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
        return dir
    }()

    func update(_ change: (inout Stored) -> Void) {
        var new = data
        change(&new)
        if new == data { return }
        data = new
        save()
    }

    /** Perhaps there is space again. */
    func retry() { if failed { save() } }

    private func key(create: Bool) -> Data? {
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "schlummerfunk", kSecAttrAccount as String: account]
        var found: CFTypeRef?
        var read = query
        read[kSecReturnData as String] = true
        if SecItemCopyMatching(read as CFDictionary, &found) == errSecSuccess, let key = found as? Data, key.count == 32 { return key }
        if !create { return nil }
        let new = Crypto.randomBytes(32)
        var add = query
        add[kSecValueData as String] = new
        // Never leaves this phone, not even in a backup. Usable behind the lock screen.
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemDelete(query as CFDictionary)
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess ? new : nil
    }

    private func read() -> Stored {
        guard let bytes = try? Data(contentsOf: file) else { return Stored() } // the first start
        if let key = key(create: false), let plain = Crypto.open(key, bytes.base64, aad: "store"), let stored = Store.decode(plain) { return stored }
        Diag.log("store cannot be read")
        unreadable = true
        return Stored()
    }

    /** Fields that an older version did not have keep their defaults. */
    static func decode(_ json: Data) -> Stored? {
        guard let defaults = try? JSONSerialization.jsonObject(with: JSONEncoder().encode(Stored())) as? [String: Any],
              let given = try? JSONSerialization.jsonObject(with: json) as? [String: Any],
              let merged = try? JSONSerialization.data(withJSONObject: merge(defaults, given)) else { return nil }
        return try? JSONDecoder().decode(Stored.self, from: merged)
    }

    private static func merge(_ defaults: [String: Any], _ given: [String: Any]) -> [String: Any] {
        var result = defaults
        for (k, v) in given {
            if let a = defaults[k] as? [String: Any], let b = v as? [String: Any], !a.isEmpty { result[k] = merge(a, b) } else if !(v is NSNull) { result[k] = v }
        }
        return result
    }

    private func save() {
        failed = true
        if unreadable { // perhaps it can be read after a restart of the phone, so keep it
            unreadable = false
            try? FileManager.default.removeItem(at: file.appendingPathExtension("unreadable"))
            try? FileManager.default.copyItem(at: file, to: file.appendingPathExtension("unreadable"))
        }
        guard let key = key(create: true), let json = try? JSONEncoder().encode(data) else { return Diag.log("store cannot be encrypted") }
        guard let bytes = Data(base64Encoded: Crypto.seal(key, json, aad: "store")), !bytes.isEmpty else { return Diag.log("store cannot be encrypted") }
        do {
            try bytes.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            failed = false
        } catch { Diag.log("store cannot be written") }
    }
}

/** The activity log for the user. It stays on this phone for two weeks. */
final class EventLog {
    private let file = Store.folder.appendingPathComponent("events.jsonl")
    private let lock = NSLock()

    init() {
        let limit = wallClockMs() - 14 * 24 * 3600_000
        let entries = read()
        if entries.contains(where: { $0.time < limit }) || entries.count > 5000 {
            let kept = entries.filter { $0.time >= limit }.suffix(4000).map { Wire.encode($0) + "\n" }.joined()
            try? Data(kept.utf8).write(to: file, options: .atomic)
        }
    }

    private func read() -> [LogEntry] {
        guard let text = try? String(contentsOf: file, encoding: .utf8) else { return [] }
        return text.split(separator: "\n").compactMap { Wire.decode(LogEntry.self, String($0)) }
    }

    func add(_ kind: LogKind, _ who: String = "", detail: String = "") {
        Diag.log("event \(kind.rawValue) \(detail)")
        lock.lock()
        defer { lock.unlock() }
        let line = Data((Wire.encode(LogEntry(time: wallClockMs(), kind: kind, who: who, detail: detail)) + "\n").utf8)
        if let handle = try? FileHandle(forWritingTo: file) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: line)
        } else { try? line.write(to: file, options: .completeFileProtectionUntilFirstUserAuthentication) }
    }

    func latest() -> [LogEntry] {
        lock.lock()
        defer { lock.unlock() }
        return read().suffix(300).reversed()
    }
}

/** Technical report about a night, for finding errors. Contains no addresses, names or keys. */
enum Diag {
    private static let lock = NSLock()
    private static let dir = Store.folder.appendingPathComponent("report", isDirectory: true)
    static let file = dir.appendingPathComponent("report.txt")
    private static let old = dir.appendingPathComponent("report-old.txt")
    private static let format: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "MM-dd HH:mm:ss.SSS"
        return f
    }()
    private static let address = try? NSRegularExpression(pattern:
        #"\b\d{1,3}(\.\d{1,3}){3}\b|\b(?:[0-9a-fA-F]{1,4}:){3,}[0-9a-fA-F:]*|(?:[0-9a-fA-F]{1,4}:)*[0-9a-fA-F]{0,4}::[0-9a-fA-F:]*"#)

    static func log(_ text: String) {
        let message = address?.stringByReplacingMatches(in: text, range: NSRange(text.startIndex..., in: text), withTemplate: "<address>") ?? text
        lock.lock()
        defer { lock.unlock() }
        #if DEBUG
        print("schlummerfunk", message)
        #endif
        let fm = FileManager.default
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        if let size = (try? fm.attributesOfItem(atPath: file.path))?[.size] as? Int, size > 2_000_000 {
            try? fm.removeItem(at: old)
            try? fm.moveItem(at: file, to: old)
        }
        let line = Data((format.string(from: Date()) + " " + message + "\n").utf8)
        if let handle = try? FileHandle(forWritingTo: file) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: line)
        } else { try? line.write(to: file) }
    }

    /** Both parts in one file, for sharing. */
    static func report() -> URL? {
        lock.lock()
        defer { lock.unlock() }
        var all = Data()
        for f in [old, file] { if let d = try? Data(contentsOf: f) { all.append(d) } }
        let out = FileManager.default.temporaryDirectory.appendingPathComponent("schlummerfunk-report.txt")
        return (try? all.write(to: out, options: .atomic)) != nil ? out : nil
    }
}
