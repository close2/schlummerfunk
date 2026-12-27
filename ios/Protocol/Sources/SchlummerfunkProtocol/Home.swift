import Foundation
#if canImport(Network)
import Network
#endif

/** What a smart home learns about one baby. Never sound, pictures or addresses. `id` is random and stays the same. */
struct HomeState: Equatable {
    var id: String
    var name: String
    var noise = false
    var motion = false
    /** Phones are connected and the microphone works, so silence really means silence. */
    var listening = false
    var battery: Int?
    var charging: Bool?
    /** The names of the Android app, see `HomeState.name`. */
    var problem: String?

    var fields: [String: Any] {
        ["noise": noise, "motion": motion, "listening": listening, "battery": battery ?? NSNull(), "charging": charging ?? NSNull(), "problem": problem ?? "none"] as [String: Any]
    }

    var json: String { HomeState.text(fields) }

    /** Always in the same order, so that equal states are equal texts. */
    static func text(_ object: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: object, options: [.withoutEscapingSlashes, .sortedKeys]) else { return "{}" }
        return String(decoding: data, as: UTF8.self)
    }

    /** "babyBattery" is "baby_battery" there: an automation must not depend on the kind of phone. */
    static func name(_ reason: AlarmReason) -> String {
        reason.rawValue.map { $0.isUppercase ? "_" + $0.lowercased() : String($0) }.joined()
    }
}

/** The topics of Home Assistant: https://www.home-assistant.io/integrations/mqtt/#mqtt-discovery */
enum HomeAssistant {
    private static let root = "schlummerfunk"
    static func aliveTopic(_ phone: String) -> String { "\(root)/\(phone)/alive" }
    static func stateTopic(_ state: HomeState) -> String { "\(root)/\(state.id)/state" }

    /** Announces the sensors of one baby, so that nobody has to write a configuration. */
    static func discovery(_ state: HomeState, phone: String) -> [(topic: String, text: String)] {
        func sensor(_ platform: String, _ key: String, _ name: String, _ template: String, _ more: [String: Any] = [:]) -> (topic: String, text: String) {
            var o: [String: Any] = [
                "name": name,
                "unique_id": "\(root)_\(state.id)_\(key)",
                "object_id": "\(root)_\(state.name)_\(key)".lowercased().replacingOccurrences(of: "[^a-z0-9]+", with: "_", options: .regularExpression),
                "state_topic": stateTopic(state),
                "availability_topic": aliveTopic(phone),
                "value_template": template,
                "device": ["identifiers": ["\(root)_\(state.id)"], "name": state.name, "manufacturer": root, "model": root] as [String: Any],
            ]
            more.forEach { o[$0.key] = $0.value }
            return ("homeassistant/\(platform)/\(root)_\(state.id)/\(key)/config", HomeState.text(o))
        }
        func flag(_ key: String, _ name: String, _ kind: String) -> (topic: String, text: String) {
            sensor("binary_sensor", key, name, "{{ 'ON' if value_json.\(key) else 'OFF' }}", ["device_class": kind])
        }
        return [
            flag("noise", "Noise", "sound"), flag("motion", "Motion", "motion"), flag("listening", "Listening", "running"), flag("charging", "Charging", "battery_charging"),
            sensor("sensor", "battery", "Battery", "{{ value_json.battery }}", ["device_class": "battery", "unit_of_measurement": "%", "entity_category": "diagnostic"]),
            sensor("sensor", "problem", "Problem", "{{ value_json.problem }}"),
        ]
    }
}

/** For a webhook: one message for everything that has changed. */
enum HomeEvents {
    static func message(_ event: String, _ state: HomeState?, phone: String) -> String {
        var o: [String: Any] = state?.fields ?? [:]
        o["event"] = event
        o["phone"] = phone
        if let s = state { o["baby"] = s.name }
        return HomeState.text(o)
    }

    /** Names of the events between two states of the same baby. The battery alone is not worth a message. */
    static func changes(_ old: HomeState?, _ new: HomeState) -> [String] {
        var result: [String] = []
        if (old?.noise ?? false) != new.noise { result.append(new.noise ? "noise" : "quiet") }
        if new.motion && old?.motion != true { result.append("motion") }
        if (old?.listening ?? false) != new.listening { result.append(new.listening ? "listening" : "not_listening") }
        if old?.problem != new.problem { result.append(new.problem != nil ? "problem" : "no_problem") }
        if let before = old?.charging, let after = new.charging, before != after { result.append(after ? "charging" : "not_charging") }
        return result
    }
}

/** Only reachable from the own network. `text`: a literal address. */
func isLocalAddress(_ text: String) -> Bool {
    var four = in_addr()
    if inet_pton(AF_INET, text, &four) == 1 {
        let b = withUnsafeBytes(of: &four) { Array($0) }
        return b[0] == 10 || b[0] == 127 || (b[0] == 172 && (16...31).contains(b[1])) || (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254)
    }
    var six = in6_addr()
    let plain = text.split(separator: "%", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
    guard inet_pton(AF_INET6, plain, &six) == 1 else { return false }
    let b = withUnsafeBytes(of: &six) { Array($0) }
    return b[0] & 0xfe == 0xfc || (b[0] == 0xfe && b[1] & 0x80 == 0x80) || (b.dropLast().allSatisfy { $0 == 0 } && b[15] == 1)
}

enum Webhook {
    /** Without encryption only in the own network, where most smart homes offer nothing else. */
    static func isUrl(_ text: String) -> Bool { isWebLink(text) || plain(text) != nil }

    private static func plain(_ text: String) -> URLComponents? {
        guard text.count <= 2000, text.rangeOfCharacter(from: .whitespacesAndNewlines) == nil, let c = URLComponents(string: text), c.scheme?.lowercased() == "http",
              !(c.host ?? "").isEmpty, c.user == nil, c.password == nil, (1...65535).contains(c.port ?? 80) else { return nil }
        return c
    }

    /** Host and port to connect to, and what to send there. */
    static func plainRequest(_ url: String, _ json: String) -> (host: String, port: Int, bytes: Data)? {
        guard let c = plain(url), let given = c.host else { return nil }
        let host = given.trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        let port = c.port ?? 80
        let path = (c.percentEncodedPath.isEmpty ? "/" : c.percentEncodedPath) + (c.percentEncodedQuery.map { "?" + $0 } ?? "")
        let body = Data(json.utf8)
        let head = "POST \(path) HTTP/1.1\r\nHost: \(host.contains(":") ? "[\(host)]" : host):\(port)\r\nContent-Type: application/json\r\n"
            + "Content-Length: \(body.count)\r\nConnection: close\r\n\r\n"
        return (host, port, Data(head.utf8) + body)
    }

    /** The status in the first line of an answer. */
    static func status(_ answer: Data) -> Int? {
        let line = String(decoding: answer.prefix(200), as: UTF8.self).prefix { $0 != "\r\n" && $0 != "\n" && $0 != "\r" }
        let parts = line.split(separator: " ", maxSplits: 2)
        guard parts.count >= 2, parts[0] == "HTTP/1.1" || parts[0] == "HTTP/1.0", parts[1].count == 3 else { return nil }
        return Int(parts[1])
    }

    #if canImport(Network)
    /** Returns the status, or nil if nobody answers. */
    static func send(_ url: String, _ json: String) async -> Int? {
        if isWebLink(url) { return await Http.request(url, body: json)?.status }
        guard let r = plainRequest(url, json), let port = NWEndpoint.Port(rawValue: UInt16(r.port)) else { return nil }
        return await withCheckedContinuation { done in PlainPost(r.host, port, r.bytes) { done.resume(returning: $0) }.start() }
    }

    /** iOS forbids unencrypted requests for the whole app or not at all, so this one is made by hand, and stays in the own network. */
    private final class PlainPost {
        private let connection: NWConnection
        private let bytes: Data
        private let queue = DispatchQueue(label: "webhook")
        private var answer = Data()
        private var done: ((Int?) -> Void)?

        init(_ host: String, _ port: NWEndpoint.Port, _ bytes: Data, _ done: @escaping (Int?) -> Void) {
            let tcp = NWProtocolTCP.Options()
            tcp.connectionTimeout = 10
            let p = NWParameters(tls: nil, tcp: tcp)
            p.preferNoProxies = true
            connection = NWConnection(host: NWEndpoint.Host(host), port: port, using: p)
            self.bytes = bytes
            self.done = done
        }

        /** The handlers keep this object alive until `finish`. */
        func start() {
            connection.stateUpdateHandler = { state in
                switch state {
                case .ready: self.ready()
                case .failed, .cancelled, .waiting: self.finish(nil)
                default: break
                }
            }
            queue.asyncAfter(deadline: .now() + 20) { self.finish(nil) }
            connection.start(queue: queue)
        }

        private func ready() {
            guard case .hostPort(let host, _)? = connection.currentPath?.remoteEndpoint else { return finish(nil) }
            let address: String
            switch host {
            case .ipv4(let a): address = "\(a)"
            case .ipv6(let a): address = "\(a)"
            default: return finish(nil)
            }
            // "%en0" may follow the address.
            guard isLocalAddress(String(address.prefix { $0 != "%" })) else { return finish(nil) }
            connection.send(content: bytes, completion: .contentProcessed { error in if error != nil { self.finish(nil) } })
            receive()
        }

        private func receive() {
            connection.receive(minimumIncompleteLength: 1, maximumLength: 1024) { data, _, complete, error in
                if let d = data { self.answer.append(d) }
                if complete || error != nil || self.answer.count >= 200 || self.answer.contains(0x0a) { self.finish(Webhook.status(self.answer)) } else { self.receive() }
            }
        }

        private func finish(_ status: Int?) {
            guard let d = done else { return }
            done = nil
            connection.stateUpdateHandler = nil
            connection.cancel()
            d(status)
        }
    }
    #endif
}
