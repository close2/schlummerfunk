import Foundation

/**
 * Decides when somebody else has to be written to, because nobody has reacted.
 * Pure logic, not thread safe. All times are monotonic milliseconds.
 */
final class Escalation {
    /** A baby that breathes in for a moment is still the same baby. */
    static let gapMs: Int64 = 60_000
    static let many = 6
    static let longPauseMs: Int64 = 30 * 60_000
    static let retryMs: Int64 = 60_000

    private var since: Int64?
    private var lastActive: Int64 = 0
    private var nextAt: Int64 = 0
    private var round = 0
    private var confirmed = false

    /**
     * Call it often. `active`: there is a problem right now, and nobody has confirmed it.
     * Returns the number of the attempt, starting at 0, if it is time for one. Every attempt can reach another person.
     */
    func update(_ now: Int64, active: Bool, delayMs: Int64, repeatMs: Int64) -> Int? {
        if since != nil && now - lastActive > Escalation.gapMs { // over, the next problem is a new one
            since = nil
            confirmed = false
            round = 0
        }
        if !active { return nil }
        lastActive = now
        let start: Int64
        if let s = since { start = s } else { start = now; since = now }
        // The pause also holds between two problems: a restless night must not become a message every minute.
        if confirmed || now - start < delayMs || now < nextAt { return nil }
        nextAt = now + (round + 1 >= Escalation.many ? max(repeatMs, Escalation.longPauseMs) : repeatMs)
        round += 1
        return round - 1
    }

    /** Somebody has reacted. The same problem reaches nobody any more. */
    func confirm() {
        if since != nil { confirmed = true }
    }

    /** It could not be delivered at all, so do not wait for the whole pause. */
    func failed(_ now: Int64) { nextAt = min(nextAt, now + Escalation.retryMs) }
}

/** What can be entered as a phone number. Short numbers are left out: they are emergency calls and expensive services. */
func isPhoneNumber(_ text: String) -> Bool {
    let digits = text.filter { $0.isASCII && $0.isNumber }.count
    let plus = text.lastIndex(of: "+").map { text.distance(from: text.startIndex, to: $0) } ?? -1
    return text.allSatisfy { ($0.isASCII && $0.isNumber) || "+ ()-/.".contains($0) } && (6...15).contains(digits) && plus <= 0
}

/** Links that a parent phone may open on the baby phone. */
func isWebLink(_ text: String) -> Bool {
    guard text.count <= 2000, text.rangeOfCharacter(from: .whitespacesAndNewlines) == nil, let c = URLComponents(string: text) else { return false }
    return c.scheme?.lowercased() == "https" && !(c.host ?? "").isEmpty && c.user == nil && c.password == nil
}

/** "Listen to this: https://…", as apps share it. */
func findWebLink(_ text: String) -> String? {
    guard let r = text.range(of: "https://\\S+", options: .regularExpression) else { return nil }
    let link = String(text[r])
    return isWebLink(link) ? link : nil
}
