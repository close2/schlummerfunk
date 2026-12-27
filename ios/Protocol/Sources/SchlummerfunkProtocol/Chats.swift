import Foundation

/** The user's own bot. A bot can only write to people who have pressed "Start" in its chat, or to groups it is in. */
enum Telegram {
    /** For tests. */
    static var api = "https://api.telegram.org"

    /** Part of the link to the bot. Whoever starts the bot with it is the right person. */
    static let code = newCode()

    /** Cannot be guessed. */
    static func newCode() -> String { Crypto.randomBytes(12).hex }

    /** `mine`: this chat was started with the link of this app. */
    struct Chat: Equatable, Identifiable {
        var id: String
        var name: String
        var mine: Bool
    }

    static func isToken(_ text: String) -> Bool { text.range(of: "^\\d+:[A-Za-z0-9_-]{20,}$", options: .regularExpression) != nil }
    static func link(_ bot: String) -> String { "https://t.me/\(bot)?start=\(code)" }
    static func url(_ token: String, _ method: String) -> String { "\(api)/bot\(Http.encode(token).replacingOccurrences(of: "%3A", with: ":"))/\(method)" }
    static func message(chat: String, text: String) -> String { Http.string(["chat_id": chat, "text": text]) }

    /** Name of the bot, without @. Nil: no connection. Empty: Telegram does not know the key. */
    static func bot(_ token: String) async -> String? {
        guard let (status, answer) = await Http.request(url(token, "getMe")) else { return nil }
        if status == 401 || status == 404 { return "" }
        return (Http.json(answer)?["result"] as? [String: Any])?.text("username")
    }

    /** Who has written to the bot in the last 24 hours, latest first. Nil: no connection. */
    static func chats(_ token: String) async -> [Chat]? {
        guard let (status, answer) = await Http.request(url(token, "getUpdates")), status == 200 else { return nil }
        return parse(answer, code: code)
    }

    static func parse(_ answer: String, code: String) -> [Chat]? {
        guard let updates = Http.json(answer)?["result"] as? [Any] else { return nil }
        let all: [Chat] = updates.compactMap { u -> Chat? in
            guard let event = (u as? [String: Any])?.values.compactMap({ $0 as? [String: Any] }).first(where: { $0["chat"] is [String: Any] }),
                  let chat = event["chat"] as? [String: Any], let id = chat.text("id") else { return nil }
            let name = chat.text("title") ?? [chat.text("first_name"), chat.text("last_name")].compactMap { $0 }.joined(separator: " ")
            let text = (event["text"] as? String) ?? ""
            let short = String(name.prefix(60))
            return Chat(id: id, name: short.isEmpty ? id : short,
                mine: text.hasPrefix("/start") && text.trimmingCharacters(in: .whitespacesAndNewlines).hasSuffix(" " + code))
        }.reversed()
        let mine = Set(all.filter { $0.mine }.map { $0.id })
        var seen = Set<String>()
        return all.filter { seen.insert($0.id).inserted }.map { Chat(id: $0.id, name: $0.name, mine: mine.contains($0.id)) }
    }
}

/** WhatsApp has nothing for private apps. There are two ways around: the free service CallMeBot, and Meta's interface for companies. */
enum WhatsApp {
    static let callMeBotPage = "https://www.callmebot.com/blog/free-api-whatsapp-messages/"
    static let metaPage = "https://developers.facebook.com/documentation/business-messaging/whatsapp/get-started"

    /** For tests. */
    static var callMeBot = "https://api.callmebot.com"
    static var meta = "https://graph.facebook.com/v23.0"

    /** With the code of the country, both services need it. */
    static func isNumber(_ text: String) -> Bool { text.hasPrefix("+") && isPhoneNumber(text) }
    static func isTemplate(_ text: String) -> Bool { text.range(of: "^[a-z0-9_]{1,512}(:[A-Za-z]{2,3}(_[A-Za-z]{2,4})?)?$", options: .regularExpression) != nil }
    static func isId(_ text: String) -> Bool { (5...30).contains(text.count) && text.allSatisfy { $0 >= "0" && $0 <= "9" } }
    private static func digits(_ number: String) -> String { number.filter { $0 >= "0" && $0 <= "9" } }

    static func callMeBotUrl(to: String, key: String, text: String) -> String {
        "\(callMeBot)/whatsapp.php?phone=%2B\(digits(to))&text=\(Http.encode(text))&apikey=\(Http.encode(key))"
    }

    /** CallMeBot also answers with a 2xx status when it refuses: 203 for a wrong key, 201 for a missing number. */
    static func accepted(status: Int, answer: String) -> Bool {
        status == 200 && answer.range(of: "APIKey is invalid", options: .caseInsensitive) == nil
            && !answer.drop(while: { $0.isWhitespace }).lowercased().hasPrefix("error")
    }

    static func metaUrl(from: String) -> String { "\(meta)/\(from)/messages" }

    /** Without a recent message from the other person, only a template that Meta has approved may be sent. `text` is its only variable. */
    static func metaMessage(to: String, template: String, text: String) -> String {
        // Line breaks and many spaces are not allowed in a variable.
        let one = text.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
        let parts = template.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false).map(String.init)
        let body: [String: Any] = ["type": "body", "parameters": [["type": "text", "text": one]]]
        return Http.string(["messaging_product": "whatsapp", "recipient_type": "individual", "to": digits(to), "type": "template",
            "template": ["name": parts[0], "language": ["code": parts.count > 1 ? parts[1] : "en"], "components": [body]] as [String: Any]])
    }
}

/** The app writes with a Matrix account of its own, into a room with one other person. */
enum Matrix {
    enum Problem: String, Error { case server, login, busy, invite }

    /** `ownLogin`: the key was made for this app and is worthless afterwards. */
    struct Access: Equatable {
        var url: String
        var token: String
        var room: String
        var ownLogin: Bool
    }

    private static let api = "/_matrix/client/v3"

    /** @name:server */
    static func isId(_ text: String) -> Bool {
        text.count <= 255 && text.range(of: "^@[^:\\s/]+:[A-Za-z0-9.-]+(:\\d{1,5})?$", options: .regularExpression) != nil
    }

    static func isHomeserverUrl(_ text: String) -> Bool {
        guard isWebLink(text), let c = URLComponents(string: text) else { return false }
        return c.query == nil && c.fragment == nil
    }

    private static func after(_ text: String, _ c: Character) -> String { text.firstIndex(of: c).map { String(text[text.index(after: $0)...]) } ?? text }

    /** The address of the server that `id` belongs to. */
    static func server(_ id: String) async -> String {
        let name = "https://" + after(id, ":")
        guard let (status, answer) = await Http.request("\(name)/.well-known/matrix/client", follow: true), status == 200,
              var url = (Http.json(answer)?["m.homeserver"] as? [String: Any])?.text("base_url") else { return name }
        while url.hasSuffix("/") { url.removeLast() }
        return isHomeserverUrl(url) ? url : name
    }

    /** Logs in as `bot` and invites `to` to a new room. `secret`: password or access token. */
    static func connect(bot: String, secret: String, to: String, url given: String? = nil) async -> Result<Access, Problem> {
        let url: String
        if let g = given { url = g } else { url = await server(bot) }
        let login: [String: Any] = ["type": "m.login.password", "password": secret, "identifier": ["type": "m.id.user", "user": bot],
            "initial_device_display_name": "schlummerfunk"]
        guard let (status, answer) = await Http.request("\(url)\(api)/login", body: Http.string(login)) else { return .failure(.server) }
        var token = status == 200 ? Http.json(answer)?.text("access_token") : nil
        let ownLogin = token != nil
        if token == nil {
            if status == 429 { return .failure(.busy) }
            if status >= 500 { return .failure(.server) }
            guard let who = await Http.request("\(url)\(api)/account/whoami", headers: auth(secret)) else { return .failure(.server) }
            if who.status != 200 { return .failure(status == 404 && who.status == 404 ? .server : .login) }
            token = secret
        }
        let room: [String: Any] = ["preset": "trusted_private_chat", "is_direct": true, "name": "schlummerfunk", "invite": [to]]
        let made = await Http.request("\(url)\(api)/createRoom", body: Http.string(room), headers: auth(token!))
        guard let m = made, m.status == 200, let id = Http.json(m.body)?.text("room_id") else {
            if ownLogin { await logout(url: url, token: token!) }
            return .failure(made == nil ? .server : made!.status == 429 ? .busy : .invite)
        }
        return .success(Access(url: url, token: token!, room: id, ownLogin: ownLogin))
    }

    /** `to` has accepted the invitation. Nil: unknown. */
    static func joined(url: String, token: String, room: String, to: String) async -> Bool? {
        guard let (status, answer) = await Http.request("\(url)\(api)/rooms/\(Http.encode(room))/joined_members", headers: auth(token)), status == 200,
              let all = Http.json(answer)?["joined"] else { return nil }
        return (all as? [String: Any])?[to] != nil
    }

    static func logout(url: String, token: String) async { _ = await Http.request("\(url)\(api)/logout", body: "{}", headers: auth(token)) }

    static func auth(_ token: String) -> [String: String] { ["Authorization": "Bearer \(token)"] }
    /** The same `id` again is the same message, so that a repeated request does not send it twice. */
    static func sendUrl(url: String, room: String, id: String) -> String { "\(url)\(api)/rooms/\(Http.encode(room))/send/m.room.message/\(Http.encode(id))" }
    /** Mentions `to`, so that it also rings if the room is set to mentions only. */
    static func message(to: String, text: String) -> String {
        Http.string(["msgtype": "m.text", "body": text, "m.mentions": ["user_ids": [to]]])
    }
    static func roomLink(_ room: String) -> String { "https://matrix.to/#/" + Http.encode(room) }
}
