import Foundation

protocol ParentLinkActions: AnyObject {
    /** Close the peer connection, if any, and prepare for a new session. */
    func reset(sid: String)
    func sendHello(sid: String)
    func sendRestart()
}

/**
 * Decides when the parent phone asks for a session, repairs it or starts over.
 * Pure logic: time comes in as a parameter, effects go out through the actions.
 * Not thread safe; the caller uses one thread.
 */
final class ParentLink {
    enum State { case stopped, searching, connecting, connected, repairing }

    static let aliveMs: Int64 = 6_000
    static let firstPause: Int64 = 1_000
    static let longestPause: Int64 = 15_000
    static let connectLimit: Int64 = 20_000
    static let repairPause: Int64 = 4_000
    static let repairLimit: Int64 = 12_000

    private unowned let actions: ParentLinkActions
    private(set) var state = State.stopped
    private(set) var sid = ""
    private var since: Int64 = 0
    private var nextSend: Int64 = 0
    private var pause = ParentLink.firstPause

    init(actions: ParentLinkActions) { self.actions = actions }

    func start(_ now: Int64) { newSession(now) }

    func stop() { state = .stopped }

    private func newSession(_ now: Int64) {
        sid = Crypto.randomId()
        state = .searching
        since = now
        pause = ParentLink.firstPause
        nextSend = now
        actions.reset(sid: sid)
        tick(now, alive: true)
    }

    /** The baby phone became reachable through the LAN or the server: do not wait for the next retry. */
    func onReachable(_ now: Int64) {
        if state == .searching {
            pause = ParentLink.firstPause
            nextSend = now
        } else if state == .repairing { nextSend = now }
        tick(now, alive: false)
    }

    /** True if the offer belongs to this session and must be answered. */
    func onOffer(_ now: Int64, to: String?) -> Bool {
        if state == .stopped || to != sid { return false }
        if state == .searching {
            state = .connecting
            since = now
        }
        return true
    }

    func onNetworkChange(_ now: Int64) {
        switch state {
        case .connected: repair(now)
        case .searching, .repairing: onReachable(now)
        default: break
        }
    }

    func onFailed(_ now: Int64) {
        switch state {
        case .connected: repair(now)
        case .connecting: newSession(now)
        default: break
        }
    }

    /** The baby phone has closed the session, or does not know it because its app was restarted. */
    func onBye(_ now: Int64) {
        if state != .stopped && state != .searching { newSession(now) }
    }

    private func repair(_ now: Int64) {
        state = .repairing
        since = now
        nextSend = now
        tick(now, alive: false)
    }

    /** `alive`: heartbeat and sound arrived within the last `aliveMs`. */
    func tick(_ now: Int64, alive: Bool) {
        switch state {
        case .stopped: break
        case .searching:
            if now >= nextSend {
                actions.sendHello(sid: sid)
                nextSend = now + pause
                pause = min(pause * 2, ParentLink.longestPause)
            }
        case .connecting:
            if alive && now > since { state = .connected }
            else if now - since >= ParentLink.connectLimit { newSession(now) }
        case .connected:
            if !alive { repair(now) }
        case .repairing:
            if alive && now - since >= 1000 { state = .connected }
            else if now - since >= ParentLink.repairLimit { newSession(now) }
            else if now >= nextSend {
                actions.sendRestart()
                nextSend = now + ParentLink.repairPause
            }
        }
    }
}
