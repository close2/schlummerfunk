package monster.hexe.schlummerfunk.protocol

import kotlinx.serialization.Serializable

/**
 * [urgent]: the baby cannot be heard, this may wake the parents. Everything else gets a gentle chime.
 * [repeats]: rings again some minutes after it was silenced. [brief]: becomes quiet by itself.
 * [reminds]: comes back now and then until somebody has confirmed it.
 */
@Serializable
enum class AlarmReason(val urgent: Boolean = false, val repeats: Boolean = false, val brief: Boolean = false,
    val reminds: Boolean = false) {
    /** The connection worked and is gone: no heartbeat or no sound from the baby phone. */
    CONNECTION(urgent = true, repeats = true),
    /** The microphone delivers nothing, or only digital silence. */
    MICROPHONE(urgent = true, repeats = true),
    BABY_HOT(urgent = true),
    /** This phone cannot play what it receives. */
    PLAYBACK(urgent = true, repeats = true),
    /** The volume of this phone is at zero. */
    MUTED(brief = true),
    /** The sound of the baby has moved to headphones, a car or the like. */
    OUTPUT(brief = true),
    /** "Do not disturb" silences this app. Perhaps only the screen can still tell. */
    DISTURBED(brief = true, reminds = true),
    /** There was no connection since the start. Probably somebody is setting things up and holds the phone, but maybe not. */
    NOT_CONNECTED(brief = true, reminds = true),
    /** Somebody has pressed "stop" on the baby phone. */
    STOPPED(brief = true),
    NOISE(repeats = true),
    MOTION,
    BABY_BATTERY,
    BABY_UNPLUGGED,
    PARENT_BATTERY,
    /** The app on this phone was killed and has restarted itself. If the connection does not return, that rings, too. */
    WATCHDOG,
}

enum class LinkHealth { WAITING, OK, WARNING, LOST }

/** Turns "when did I last hear from the baby phone" into a health. */
class LinkWatch(private val startedAt: Long) {
    private var last: Long? = null

    fun alive(now: Long) {
        last = now
    }

    fun health(now: Long, warnMs: Long, alarmMs: Long): LinkHealth {
        val last = last ?: return if (now - startedAt >= maxOf(alarmMs, FIRST_CONNECT_MS)) LinkHealth.LOST else LinkHealth.WAITING
        val silent = now - last
        return when {
            silent >= alarmMs -> LinkHealth.LOST
            silent >= warnMs -> LinkHealth.WARNING
            else -> LinkHealth.OK
        }
    }

    companion object {
        const val FIRST_CONNECT_MS = 60_000L
    }
}

/**
 * Remembers which problems exist and which of them the user has silenced.
 * A silenced connection or microphone problem rings again after [repeatMs] if it still exists.
 */
class AlarmBook(private val repeatMs: Long = 5 * 60_000L, private val briefMs: Long = 20_000L,
    private val remindMs: Long = 10 * 60_000L) {
    private class Entry(var silencedAt: Long? = null, var since: Long? = null, var confirmed: Boolean = false)

    private val entries = LinkedHashMap<Pair<String, AlarmReason>, Entry>()

    /** Returns true if this is a new problem. */
    fun set(source: String, reason: AlarmReason, active: Boolean): Boolean {
        val key = source to reason
        if (!active) {
            entries.remove(key)
            return false
        }
        if (key in entries) return false
        entries[key] = Entry()
        return true
    }

    fun silence(now: Long) = entries.values.forEach {
        if (it.silencedAt == null) it.silencedAt = now
        it.confirmed = true
    }

    fun forget(source: String) = entries.keys.removeAll { it.first == source }

    fun ringing(now: Long): List<Pair<String, AlarmReason>> = entries.mapNotNull { (key, entry) ->
        val since = entry.since ?: now.also { entry.since = it }
        if (key.second.brief && entry.silencedAt == null && now - since >= briefMs) entry.silencedAt = now
        val silenced = entry.silencedAt
        if (silenced != null && key.second.repeats && now - silenced >= repeatMs) {
            entry.silencedAt = null
            entry.since = now
        }
        if (silenced != null && key.second.reminds && !entry.confirmed && now - silenced >= remindMs) {
            entry.silencedAt = null
            entry.since = now
        }
        key.takeIf { entry.silencedAt == null }
    }

    /** For how long it has been ringing. */
    fun age(source: String, reason: AlarmReason, now: Long): Long = entries[source to reason]?.takeIf { it.silencedAt == null }?.since?.let { now - it } ?: 0

    fun active(): List<Pair<String, AlarmReason>> = entries.keys.toList()
}

/** Battery warning with hysteresis: rings at 20 % and again at 10 %, never while charging. */
class BatteryWatch {
    private var warnedAt = 101

    /** Null: unknown. Returns true once for every limit that is crossed. */
    fun update(percent: Int?, charging: Boolean?): Boolean {
        if (percent == null) return false
        if (charging == true || percent > 25) {
            warnedAt = 101
            return false
        }
        val limit = LIMITS.lastOrNull { percent <= it } ?: return false
        if (limit >= warnedAt) return false
        warnedAt = limit
        return true
    }

    private companion object {
        val LIMITS = listOf(20, 10, 5)
    }
}
