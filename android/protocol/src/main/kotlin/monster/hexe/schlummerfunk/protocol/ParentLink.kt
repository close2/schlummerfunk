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
    /** Sessions since the last one that worked, or since something has changed. */
    private var attempts = 0

    /** The baby is heard on the emergency path. After some attempts in vain there is no hurry, and each one costs messages. */
    var calm = false
    private val slow get() = calm && attempts >= QUICK_ATTEMPTS

    fun start(now: Long) = newSession(now)

    fun stop() {
        state = State.STOPPED
    }

    private fun newSession(now: Long) {
        attempts++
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
        onChance(now)
        tick(now, false)
    }

    /** Something is different now, for example there is a relay: a slow attempt does not have to end first. */
    fun onChance(now: Long) {
        val waiting = slow && state == State.CONNECTING && now - since >= REPAIR_PAUSE
        attempts = 0
        if (waiting) newSession(now)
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
            State.CONNECTING -> onChance(now)
            State.STOPPED -> {}
        }
    }

    fun onFailed(now: Long) {
        when (state) {
            State.CONNECTED -> repair(now)
            State.CONNECTING -> if (!slow) newSession(now)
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
                now - since >= if (slow) SLOW_LIMIT else CONNECT_LIMIT -> newSession(now)
            }
            State.CONNECTED -> if (alive) attempts = 0 else repair(now)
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
        const val SLOW_LIMIT = 60_000L
        const val QUICK_ATTEMPTS = 3
        const val REPAIR_PAUSE = 4_000L
        const val REPAIR_LIMIT = 12_000L
    }
}
