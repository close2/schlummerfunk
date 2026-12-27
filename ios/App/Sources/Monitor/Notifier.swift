import Foundation

/** Writes to somebody who has no paired phone at hand. An iPhone lets no app call or send SMS by itself. */
final class Notifier {
    private let log: EventLog
    /** The latest result of every channel, for the user interface. */
    private(set) var results: [Channel: Bool] = [:]

    init(log: EventLog) { self.log = log }

    /**
     * All messages at once. [done]: on the main queue, whether anything worked. [only]: a test of one channel.
     */
    func send(_ reach: Reach, text: String, only: Channel? = nil, done: @escaping (Bool) -> Void = { _ in }) {
        var jobs: [(Channel, () async -> Bool)] = []
        if reach.telegram { jobs.append((.telegram, { await Notifier.post(Telegram.url(reach.telegramToken, "sendMessage"), Telegram.message(chat: reach.telegramChat, text: text)) })) }
        if !reach.ntfyUrl.isEmpty {
            jobs.append((.ntfy, { await Notifier.post(reach.ntfyUrl, text, headers: ["Priority": "5", "Tags": "baby", "Title": "schlummerfunk"], type: "text/plain; charset=utf-8") }))
        }
        if !reach.matrixRoom.isEmpty {
            jobs.append((.matrix, { await Notifier.post(Matrix.sendUrl(url: reach.matrixUrl, room: reach.matrixRoom, id: UUID().uuidString),
                Matrix.message(to: reach.matrixTo, text: text), headers: Matrix.auth(reach.matrixToken), method: "PUT") }))
        }
        if reach.whatsapp {
            jobs.append((.whatsapp, {
                reach.whatsappMeta
                    ? await Notifier.post(WhatsApp.metaUrl(from: reach.whatsappFrom), WhatsApp.metaMessage(to: reach.whatsappTo, template: reach.whatsappTemplate, text: text),
                        headers: Matrix.auth(reach.whatsappToken))
                    : await Notifier.post(WhatsApp.callMeBotUrl(to: reach.whatsappTo, key: reach.whatsappKey, text: text), nil, method: "GET", accepted: WhatsApp.accepted)
            }))
        }
        if reach.signal {
            // https://github.com/bbernhard/signal-cli-rest-api. Signal itself offers nothing for apps.
            let to = reach.signalTo.filter(isPhoneNumber).map(Notifier.clean)
            var url = reach.signalUrl
            while url.hasSuffix("/") { url.removeLast() }
            let body = Http.string(["message": text, "number": Notifier.clean(reach.signalFrom), "recipients": to])
            jobs.append((.signal, { await Notifier.post(url + "/v2/send", body) }))
        }
        jobs = jobs.filter { only == nil || $0.0 == only }
        if jobs.isEmpty { return done(false) }
        let todo = jobs
        Task { [weak self] in
            var any = false
            await withTaskGroup(of: (Channel, Bool).self) { group in
                for (channel, job) in todo { group.addTask { (channel, await job()) } }
                for await (channel, ok) in group {
                    if ok { any = true }
                    await MainActor.run {
                        self?.results[channel] = ok
                        self?.log.add(ok ? .notified : .notifyFailed, detail: channel.rawValue)
                    }
                }
            }
            let result = any
            await MainActor.run { done(result) }
        }
    }

    private static func clean(_ number: String) -> String { number.filter { ($0.isASCII && $0.isNumber) || $0 == "+" } }

    private static func post(_ url: String, _ body: String?, headers: [String: String] = [:], type: String = "application/json", method: String = "POST",
                             accepted: (Int, String) -> Bool = { _, _ in true }) async -> Bool {
        for attempt in 0..<3 {
            if attempt > 0 { try? await Task.sleep(nanoseconds: UInt64(attempt) * 4_000_000_000) }
            let answer = await Http.request(url, body: body, headers: headers, type: type, method: method)
            Diag.log("notify: answer \(answer.map { String($0.status) } ?? "-")") // never the address: it may contain a key
            guard let a = answer else { continue }
            if (200...299).contains(a.status) { return accepted(a.status, a.body) }
            if (400...499).contains(a.status) && a.status != 429 { return false } // wrong key or address, again will not help
        }
        return false
    }
}
