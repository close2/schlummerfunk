package monster.hexe.schlummerfunk.protocol

import kotlinx.serialization.Serializable

@Serializable
enum class AlarmReason(val repeats: Boolean) {
    /** No heartbeat or no sound from the baby phone. */
    CONNECTION(true),
    /** The microphone delivers nothing, or only digital silence. */
    MICROPHONE(true),
    NOISE(false),
    MOTION(false),
    BABY_BATTERY(false),
    BABY_UNPLUGGED(false),
    BABY_HOT(false),
    PARENT_BATTERY(false),
    /** The app on this phone was killed and has restarted itself. */
    WATCHDOG(false),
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
class AlarmBook(private val repeatMs: Long = 5 * 60_000L) {
    private class Entry(var silencedAt: Long? = null)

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

    fun silence(now: Long) = entries.values.forEach { if (it.silencedAt == null) it.silencedAt = now }

    fun forget(source: String) = entries.keys.removeAll { it.first == source }

    fun ringing(now: Long): List<Pair<String, AlarmReason>> = entries.mapNotNull { (key, entry) ->
        val silenced = entry.silencedAt
        if (silenced != null && key.second.repeats && now - silenced >= repeatMs) entry.silencedAt = null
        key.takeIf { entry.silencedAt == null }
    }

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
