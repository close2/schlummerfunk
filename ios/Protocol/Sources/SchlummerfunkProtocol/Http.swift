import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/** Small requests to web services. */
enum Http {
    private final class NoRedirects: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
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

    private static let following = URLSession(configuration: configuration())
    private static let plain = URLSession(configuration: configuration(), delegate: NoRedirects(), delegateQueue: nil)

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
            (follow ? following : plain).dataTask(with: request) { data, response, _ in
                guard let http = response as? HTTPURLResponse else { return done.resume(returning: nil) }
                let ok = (200...299).contains(http.statusCode)
                done.resume(returning: (http.statusCode, ok ? String(decoding: data ?? Data(), as: UTF8.self) : ""))
            }.resume()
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
