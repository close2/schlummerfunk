package monster.hexe.schlummerfunk.protocol

/**
 * Decides when the parent phone asks for a session, repairs it or starts over.
 * Pure logic: time comes in as a parameter, effects go out through [Actions].
 * Not thread safe; the caller uses one thread.
 */
class ParentLink(private val actions: Actions) {
    interface Actions {
        /** Close the peer connection, if any, and prepare for a new session. */
        fun reset(sid: String)
        fun sendHello(sid: String)
        fun sendRestart()
    }

    enum class State { STOPPED, SEARCHING, CONNECTING, CONNECTED, REPAIRING }

    var state = State.STOPPED
        private set
    var sid = ""
        private set
    private var since = 0L
    private var nextSend = 0L
    private var pause = FIRST_PAUSE

    fun start(now: Long) = newSession(now)

    fun stop() {
        state = State.STOPPED
    }

    private fun newSession(now: Long) {
        sid = Crypto.randomId()
        state = State.SEARCHING
        since = now
        pause = FIRST_PAUSE
        nextSend = now
        actions.reset(sid)
        tick(now, true)
    }

    /** The baby phone became reachable through the LAN or the server: do not wait for the next retry. */
    fun onReachable(now: Long) {
        if (state == State.SEARCHING) {
            pause = FIRST_PAUSE
            nextSend = now
        } else if (state == State.REPAIRING) nextSend = now
        tick(now, false)
    }

    /** True if the offer belongs to this session and must be answered. */
    fun onOffer(now: Long, to: String?): Boolean {
        if (state == State.STOPPED || to != sid) return false
        if (state == State.SEARCHING) {
            state = State.CONNECTING
            since = now
        }
        return true
    }

    fun onNetworkChange(now: Long) {
        when (state) {
            State.CONNECTED -> repair(now)
            State.SEARCHING, State.REPAIRING -> onReachable(now)
            else -> {}
        }
    }

    fun onFailed(now: Long) {
        when (state) {
            State.CONNECTED -> repair(now)
            State.CONNECTING -> newSession(now)
            else -> {}
        }
    }

    /** The baby phone has closed the session, or does not know it because its app was restarted. */
    fun onBye(now: Long) {
        if (state != State.STOPPED && state != State.SEARCHING) newSession(now)
    }

    private fun repair(now: Long) {
        state = State.REPAIRING
        since = now
        nextSend = now
        tick(now, false)
    }

    /** [alive]: heartbeat and sound arrived within the last [ALIVE_MS]. */
    fun tick(now: Long, alive: Boolean) {
        when (state) {
            State.STOPPED -> {}
            State.SEARCHING -> if (now >= nextSend) {
                actions.sendHello(sid)
                nextSend = now + pause
                pause = (pause * 2).coerceAtMost(LONGEST_PAUSE)
            }
            State.CONNECTING -> when {
                alive && now > since -> state = State.CONNECTED
                now - since >= CONNECT_LIMIT -> newSession(now)
            }
            State.CONNECTED -> if (!alive) repair(now)
            State.REPAIRING -> when {
                alive && now - since >= 1000 -> state = State.CONNECTED
                now - since >= REPAIR_LIMIT -> newSession(now)
                now >= nextSend -> {
                    actions.sendRestart()
                    nextSend = now + REPAIR_PAUSE
                }
            }
        }
    }

    companion object {
        const val ALIVE_MS = 6_000L
        const val FIRST_PAUSE = 1_000L
        const val LONGEST_PAUSE = 15_000L
        const val CONNECT_LIMIT = 20_000L
        const val REPAIR_PAUSE = 4_000L
        const val REPAIR_LIMIT = 12_000L
    }
}
