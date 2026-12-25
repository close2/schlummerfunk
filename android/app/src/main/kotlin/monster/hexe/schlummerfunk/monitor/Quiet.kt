package monster.hexe.schlummerfunk.monitor

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager

/**
 * Keeps the baby phone from waking the child: messages and calls of other apps make no sound while it watches.
 * An alarm clock of the user still rings, so the parents are told about it.
 */
class Quiet(private val context: Context, private val store: Store?) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val clock = context.getSystemService(AlarmManager::class.java)

    /** Other apps can make a sound. */
    val loud: Boolean get() = audio.ringerMode == AudioManager.RINGER_MODE_NORMAL &&
        manager.currentInterruptionFilter.let { it == NotificationManager.INTERRUPTION_FILTER_ALL || it == NotificationManager.INTERRUPTION_FILTER_UNKNOWN }

    /** When the next alarm clock rings, if that is within a day. */
    val alarmAt: Long? get() = clock.nextAlarmClock?.triggerTime?.takeIf { it - System.currentTimeMillis() in 0..24 * 3600_000L }

    /** Does nothing without the permission, or if the phone is quiet already. */
    fun on() {
        if (store == null || store.data.quieted || !loud || !manager.isNotificationPolicyAccessGranted) return
        if (set(NotificationManager.INTERRUPTION_FILTER_ALARMS)) store.update { it.copy(quieted = true) }
    }

    /** Only what this app has switched on. Remembered, so that it also works after a crash. */
    fun off() {
        if (store?.data?.quieted != true) return
        store.update { it.copy(quieted = false) }
        // Somebody may have chosen something else in the meantime.
        if (manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALARMS) set(NotificationManager.INTERRUPTION_FILTER_ALL)
    }

    private fun set(filter: Int) = try {
        manager.setInterruptionFilter(filter)
        true
    } catch (e: SecurityException) {
        Diag.log("cannot silence the phone")
        false
    }
}
