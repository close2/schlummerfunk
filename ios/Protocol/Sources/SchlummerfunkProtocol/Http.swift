import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/** Small requests to web services. */
enum Http {
    private static let maxBytes = 512 * 1024

    /** Collects answers, but no endless ones. */
    private final class Loader: NSObject, URLSessionDataDelegate {
        typealias Done = (HTTPURLResponse?, Data) -> Void
        private let follow: Bool
        private let lock = NSLock()
        private var loads: [Int: (data: Data, done: Done)] = [:]
        init(follow: Bool) { self.follow = follow }

        func start(_ task: URLSessionTask, _ done: @escaping Done) {
            lock.lock()
            loads[task.taskIdentifier] = (Data(), done)
            lock.unlock()
            task.resume()
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(follow ? request : nil)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            lock.lock()
            let size = (loads[dataTask.taskIdentifier]?.data.count ?? 0) + data.count
            if size <= Http.maxBytes { loads[dataTask.taskIdentifier]?.data.append(data) }
            lock.unlock()
            if size > Http.maxBytes { dataTask.cancel() } // ends with an error
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            lock.lock()
            let load = loads.removeValue(forKey: task.taskIdentifier)
            lock.unlock()
            load?.done(error == nil ? task.response as? HTTPURLResponse : nil, load?.data ?? Data())
        }
    }

    private static func configuration() -> URLSessionConfiguration {
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 15
        c.timeoutIntervalForResource = 30
        c.httpCookieStorage = nil
        c.urlCache = nil
        return c
    }

    private static let followLoader = Loader(follow: true)
    private static let plainLoader = Loader(follow: false)
    private static let following = URLSession(configuration: configuration(), delegate: followLoader, delegateQueue: nil)
    private static let plain = URLSession(configuration: configuration(), delegate: plainLoader, delegateQueue: nil)

    /** Status and answer. The answer is empty if the status is an error. Nil: no connection. */
    static func request(_ url: String, body: String? = nil, headers: [String: String] = [:], type: String = "application/json",
                        method: String? = nil, follow: Bool = false) async -> (status: Int, body: String)? {
        guard let u = URL(string: url), let scheme = u.scheme?.lowercased(), scheme == "https" || scheme == "http" else { return nil }
        var r = URLRequest(url: u)
        r.httpMethod = method ?? (body == nil ? "GET" : "POST")
        headers.forEach { r.setValue($0.value, forHTTPHeaderField: $0.key) }
        if let body = body {
            r.setValue(type, forHTTPHeaderField: "Content-Type")
            r.httpBody = Data(body.utf8)
        }
        let request = r
        return await withCheckedContinuation { done in
            let task = (follow ? following : plain).dataTask(with: request)
            (follow ? followLoader : plainLoader).start(task) { http, data in
                guard let http = http else { return done.resume(returning: nil) }
                let ok = (200...299).contains(http.statusCode)
                done.resume(returning: (http.statusCode, ok ? String(decoding: data, as: UTF8.self) : ""))
            }
        }
    }

    private static let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.*")

    static func encode(_ text: String) -> String { text.addingPercentEncoding(withAllowedCharacters: unreserved) ?? "" }

    static func json(_ text: String) -> [String: Any]? {
        (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any]
    }

    static func string(_ object: Any) -> String {
        guard JSONSerialization.isValidJSONObject(object), let data = try? JSONSerialization.data(withJSONObject: object, options: [.withoutEscapingSlashes]) else { return "{}" }
        return String(decoding: data, as: UTF8.self)
    }
}

extension Dictionary where Key == String, Value == Any {
    /** Text or number as text. */
    func text(_ key: String) -> String? {
        switch self[key] {
        case let s as String: return s
        case let n as NSNumber: return n.stringValue
        default: return nil
        }
    }
}
