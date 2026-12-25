package monster.hexe.schlummerfunk.monitor

import android.app.AlarmManager
import android.app.AutomaticZenRule
import android.app.NotificationManager
import android.app.NotificationManager.Policy
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.service.notification.Condition
import android.service.notification.ZenPolicy
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.protocol.Ctl
import monster.hexe.schlummerfunk.ui.MainActivity

/**
 * Keeps the baby phone from waking the child: messages and calls of other apps make no sound while it watches.
 * For this the app has its own "do not disturb" profile that lets nobody through. Android combines it with the profiles of
 * the user, and the strictest one counts, so the favourites of the user's own profile do not ring either.
 * An alarm clock of the user still rings, so the parents are told about it.
 */
class Quiet(private val context: Context, private val store: Store?) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val clock = context.getSystemService(AlarmManager::class.java)
    private var active = false
    private val condition: Uri = Condition.newId(context).appendPath("watching").build()

    /** Not the ringer mode: Android calls it silent during every "do not disturb", even if favourites may ring. */
    private val rings get() = audio.getStreamVolume(AudioManager.STREAM_RING) > 0 || audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION) > 0

    /** Who or what "do not disturb" lets through, one of [Ctl.GAPS]. */
    val gaps: List<String> get() = if (rings) gaps(manager, active) else emptyList()

    /** Other apps can make a sound. */
    val loud: Boolean get() = rings && (!manager.disturbs || gaps.isNotEmpty())

    /** When the next alarm clock rings, if that is within a day. */
    val alarmAt: Long? get() = clock.nextAlarmClock?.triggerTime?.takeIf { it - System.currentTimeMillis() in 0..24 * 3600_000L }

    /** Does nothing without the permission. Also needed if "do not disturb" is on already: it may have exceptions. */
    fun on() {
        if (store == null || !manager.isNotificationPolicyAccessGranted) return
        try {
            var id = store.data.zenRule
            // The user can delete the profile. A changed or disabled one is left as it is.
            if (id.isEmpty() || manager.getAutomaticZenRule(id) == null) {
                manager.automaticZenRules.keys.forEach { runCatching { manager.removeAutomaticZenRule(it) } } // of an earlier installation or version
                id = manager.addAutomaticZenRule(rule()) ?: return
                store.update { it.copy(zenRule = id, zenVersion = VERSION) }
                active = false
            } else if (store.data.zenVersion < VERSION) {
                // Android keeps what the user has changed.
                if (Build.VERSION.SDK_INT >= 35) manager.updateAutomaticZenRule(id, rule())
                store.update { it.copy(zenVersion = VERSION) }
                active = false
            }
            if (active) return
            // If the user switches the profile off by hand, it stays off until the next start.
            manager.setAutomaticZenRuleState(id, Condition(condition, context.getString(R.string.zen_name), Condition.STATE_TRUE))
            active = true
        } catch (e: RuntimeException) { // some manufacturers change this part of Android
            Diag.log("cannot silence the phone: $e")
        }
    }

    /** Remembered, so that it also works after a crash. "Do not disturb" of the user stays as it is. */
    fun off() {
        active = false
        val data = store?.data ?: return
        try {
            if (data.quieted) { // version 0.1.5
                store.update { it.copy(quieted = false) }
                if (manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALARMS) manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            }
            if (data.zenRule.isNotEmpty() && manager.isNotificationPolicyAccessGranted && manager.getAutomaticZenRule(data.zenRule) != null)
                manager.setAutomaticZenRuleState(data.zenRule, Condition(condition, context.getString(R.string.zen_name), Condition.STATE_FALSE))
        } catch (e: RuntimeException) {
            Diag.log("cannot end the silence: $e")
        }
    }

    private fun rule(): AutomaticZenRule {
        val name = context.getString(R.string.zen_name)
        val screen = ComponentName(context, MainActivity::class.java)
        // Older versions let some apps through in every other mode, and their profiles cannot be edited by the user.
        if (Build.VERSION.SDK_INT < 35) return AutomaticZenRule(name, null, screen, condition, null, NotificationManager.INTERRUPTION_FILTER_ALARMS, true)
        val nobody = ZenPolicy.Builder().disallowAllSounds().allowAlarms(true).allowMedia(true).allowPriorityChannels(false)
            // What makes no sound shall not light up the room either.
            .showFullScreenIntent(false).showPeeking(false).showInAmbientDisplay(false).showLights(false).build()
        return AutomaticZenRule.Builder(name, condition).setConfigurationActivity(screen).setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            .setZenPolicy(nobody).setType(AutomaticZenRule.TYPE_OTHER).setIconResId(R.drawable.ic_status)
            .setTriggerDescription(context.getString(R.string.zen_when)).build()
    }

    companion object {
        /** Of [rule]. */
        private const val VERSION = 1

        private val NotificationManager.disturbs get() = currentInterruptionFilter.let { it != NotificationManager.INTERRUPTION_FILTER_ALL && it != NotificationManager.INTERRUPTION_FILTER_UNKNOWN }

        /** What counts now, from all profiles together. */
        private fun policy(manager: NotificationManager): Policy? = try {
            if (Build.VERSION.SDK_INT >= 30) manager.consolidatedNotificationPolicy else manager.notificationPolicy
        } catch (_: SecurityException) { null }

        private fun gaps(manager: NotificationManager, active: Boolean): List<String> {
            if (manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_PRIORITY) return emptyList()
            if (Build.VERSION.SDK_INT < 30 && active) return emptyList() // Android 10 only knows the profile of the user
            val p = policy(manager) ?: return listOf(Ctl.GAP_OTHER)
            return gaps(p.priorityCategories, p.priorityCallSenders)
        }

        fun gaps(categories: Int, callers: Int): List<String> = buildList {
            fun has(category: Int) = categories and category != 0
            if (has(Policy.PRIORITY_CATEGORY_CALLS)) add(when (callers) {
                Policy.PRIORITY_SENDERS_STARRED -> Ctl.GAP_FAVOURITES
                Policy.PRIORITY_SENDERS_CONTACTS -> Ctl.GAP_CONTACTS
                else -> Ctl.GAP_CALLS
            })
            if (has(Policy.PRIORITY_CATEGORY_REPEAT_CALLERS)) add(Ctl.GAP_REPEATED)
            if (has(Policy.PRIORITY_CATEGORY_MESSAGES) || has(Policy.PRIORITY_CATEGORY_CONVERSATIONS)) add(Ctl.GAP_MESSAGES)
            if (has(Policy.PRIORITY_CATEGORY_REMINDERS) || has(Policy.PRIORITY_CATEGORY_EVENTS)) add(Ctl.GAP_REMINDERS)
        }

        /** "Do not disturb" would also silence this app: its alarm, or the sound from and for the baby. */
        fun mutesUs(manager: NotificationManager): Boolean = when (manager.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE -> true
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> policy(manager)?.let {
                it.priorityCategories and Policy.PRIORITY_CATEGORY_ALARMS == 0 || it.priorityCategories and Policy.PRIORITY_CATEGORY_MEDIA == 0
            } ?: false
            else -> false
        }

        /** Where the user can change what this app's profile lets through. Null: there is no such page, as in the first versions of Android 15. */
        fun page(context: Context): Intent? {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT < 35 || !manager.isNotificationPolicyAccessGranted) return null
            val id = manager.automaticZenRules.keys.firstOrNull() ?: return null
            return Intent(Settings.ACTION_AUTOMATIC_ZEN_RULE_SETTINGS).putExtra(Settings.EXTRA_AUTOMATIC_ZEN_RULE_ID, id)
                .takeIf { it.resolveActivity(context.packageManager) != null }
        }
    }
}
