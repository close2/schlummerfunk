package monster.hexe.schlummerfunk.protocol

/**
 * Decides when somebody else has to be called or written to, because nobody has reacted.
 * Pure logic, not thread safe. All times are monotonic milliseconds.
 */
class Escalation {
    private var since: Long? = null
    private var lastActive = 0L
    private var nextAt = 0L
    private var round = 0
    private var confirmed = false

    /**
     * Call it often. [active]: there is a problem right now, and nobody has confirmed it.
     * Returns the number of the attempt, starting at 0, if it is time for one. Every attempt can reach another person.
     */
    fun update(now: Long, active: Boolean, delayMs: Long, repeatMs: Long): Int? {
        if (since != null && now - lastActive > GAP_MS) { // over, the next problem is a new one
            since = null
            confirmed = false
            round = 0
        }
        if (!active) return null
        lastActive = now
        val start = since ?: now.also { since = it }
        // The pause also holds between two problems: a restless night must not become a call every minute.
        if (confirmed || now - start < delayMs || now < nextAt) return null
        nextAt = now + if (round + 1 >= MANY) maxOf(repeatMs, LONG_PAUSE_MS) else repeatMs
        return round++
    }

    /** Somebody has reacted. The same problem calls nobody any more. */
    fun confirm() {
        if (since != null) confirmed = true
    }

    /** It could not be delivered at all, so do not wait for the whole pause. */
    fun failed(now: Long) { nextAt = minOf(nextAt, now + RETRY_MS) }

    companion object {
        /** A baby that breathes in for a moment is still the same baby. */
        const val GAP_MS = 60_000L
        const val MANY = 6
        const val LONG_PAUSE_MS = 30 * 60_000L
        const val RETRY_MS = 60_000L
    }
}

/** What can be entered as a phone number. Short numbers are left out: they are emergency calls and expensive services. */
fun isPhoneNumber(text: String): Boolean = text.all { it.isDigit() || it in "+ ()-/." } && text.count { it.isDigit() } in 6..15 && text.lastIndexOf('+') <= 0

/** Links that a parent phone may open on the baby phone. */
fun isWebLink(text: String): Boolean = text.length <= 2000 && try {
    java.net.URI(text).let { it.scheme.equals("https", true) && !it.host.isNullOrEmpty() && it.userInfo == null }
} catch (_: java.net.URISyntaxException) { false }

/** "Listen to this: https://…", as apps share it. */
fun findWebLink(text: String): String? = Regex("https://\\S+").find(text)?.value?.takeIf(::isWebLink)
