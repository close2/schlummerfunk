package monster.hexe.schlummerfunk.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.Playback
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.monitor.Output
import monster.hexe.schlummerfunk.monitor.Quiet
import monster.hexe.schlummerfunk.monitor.readPower
import monster.hexe.schlummerfunk.protocol.Ctl
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.Role

/** [required]: monitoring cannot work without it. [serious]: it works, but not reliably. */
class Item(val title: Int, val problem: Int, val ok: Boolean, val text: Int? = null, val required: Boolean = false, val permission: String? = null, val fix: Intent? = null,
    val serious: Boolean = required, val action: ((Context) -> Unit)? = null, val detail: String? = null)

/** Who can still ring although "do not disturb" is on. */
fun gapsText(context: Context, gaps: List<String>): String = gaps.joinToString(", ") {
    context.getString(when (it) {
        Ctl.GAP_CALLS -> R.string.gap_calls
        Ctl.GAP_CONTACTS -> R.string.gap_contacts
        Ctl.GAP_FAVOURITES -> R.string.gap_favourites
        Ctl.GAP_REPEATED -> R.string.gap_repeated
        Ctl.GAP_MESSAGES -> R.string.gap_messages
        Ctl.GAP_REMINDERS -> R.string.gap_reminders
        else -> R.string.gap_other
    })
}

private fun Context.granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

@SuppressLint("BatteryLife") // A baby monitor that sleeps is useless. The system asks the user.
fun checks(context: Context, state: UiState): List<Item> = buildList {
    val app = Uri.parse("package:" + context.packageName)
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
    val notifications = context.getSystemService(NotificationManager::class.java)
    val power = context.getSystemService(PowerManager::class.java)
    if (state.role == Role.BABY) {
        add(Item(R.string.check_mic, R.string.bad_mic, context.granted(Manifest.permission.RECORD_AUDIO), required = true, permission = Manifest.permission.RECORD_AUDIO, fix = details))
        if (state.settings.allowVideo)
            add(Item(R.string.check_camera, R.string.bad_camera, context.granted(Manifest.permission.CAMERA), permission = Manifest.permission.CAMERA, fix = details))
    }
    if (state.role == Role.BABY) {
        val quiet = Quiet(context, null)
        val allowed = notifications.isNotificationPolicyAccessGranted
        // While it watches, the app takes care of it, unless the user has changed the profile.
        val ok = if (state.settings.quietPhone && allowed && !state.running) true else !quiet.loud
        val gaps = quiet.gaps
        add(Item(R.string.check_quiet, R.string.bad_quiet, ok, if (allowed) null else R.string.check_quiet_text,
            fix = if (!allowed) Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS) else Quiet.page(context) ?: Intent("android.settings.ZEN_MODE_SETTINGS"),
            detail = if (gaps.isEmpty()) null else context.getString(R.string.gaps, gapsText(context, gaps))))
        add(Item(R.string.check_clock, R.string.bad_clock, quiet.alarmAt == null, R.string.check_clock_text, fix = Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS)))
    }
    add(Item(R.string.check_dnd, R.string.bad_dnd, !Quiet.mutesUs(notifications), R.string.check_dnd_text, serious = true, fix = Intent("android.settings.ZEN_MODE_SETTINGS")))
    add(Item(R.string.check_notifications, R.string.bad_notifications, notifications.areNotificationsEnabled(), R.string.check_notifications_text, true,
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null,
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)))
    add(Item(R.string.check_battery, R.string.bad_battery, power.isIgnoringBatteryOptimizations(context.packageName), R.string.check_battery_text,
        fix = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app), serious = true))
    add(Item(R.string.check_saver, R.string.bad_saver, !power.isPowerSaveMode, fix = Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)))
    add(Item(R.string.check_storage, R.string.bad_storage, context.filesDir.usableSpace > 100_000_000, R.string.check_storage_text, serious = true,
        fix = Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)))
    if (state.role == Role.PARENT) {
        if (state.settings.playback != Playback.ALERTS) {
            val audio = context.getSystemService(AudioManager::class.java)
            add(Item(R.string.check_media, R.string.bad_media, audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 5 >= audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
                R.string.check_media_text, serious = true, action = ::raiseVolume))
            add(Item(R.string.check_output, R.string.bad_output, Output(context).external() == null, R.string.check_output_text, fix = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)))
        }
        add(Item(R.string.check_mic, R.string.bad_mic_parent, context.granted(Manifest.permission.RECORD_AUDIO), permission = Manifest.permission.RECORD_AUDIO, fix = details))
        if (state.settings.watchdog && Build.VERSION.SDK_INT >= 31)
            add(Item(R.string.check_exact, R.string.bad_exact, context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms(), R.string.check_exact_text,
                fix = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, app)))
        if (Build.VERSION.SDK_INT >= 34)
            add(Item(R.string.check_fullscreen, R.string.bad_fullscreen, notifications.canUseFullScreenIntent(), fix = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app)))
        if (!state.settings.forceSpeaker) {
            val audio = context.getSystemService(AudioManager::class.java)
            add(Item(R.string.check_volume, R.string.bad_volume, audio.getStreamVolume(AudioManager.STREAM_ALARM) * 2 >= audio.getStreamMaxVolume(AudioManager.STREAM_ALARM),
                fix = Intent(Settings.ACTION_SOUND_SETTINGS)))
        }
        add(Item(R.string.check_connection, R.string.health_waiting, state.babies.isNotEmpty() && state.babies.all { it.health == LinkHealth.OK },
            R.string.check_connection_text.takeIf { !state.running }))
    }
    addAll(reachChecks(context, state.settings.reach))
    add(Item(R.string.check_charging, R.string.bad_charging, readPower(context).charging))
}

/** Loud enough to hear a quiet baby. Shows Android's volume control, so that it can be adjusted at once. */
fun raiseVolume(context: Context) {
    val audio = context.getSystemService(AudioManager::class.java)
    try {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2, AudioManager.FLAG_SHOW_UI)
    } catch (_: SecurityException) { // "do not disturb"
        open(context, Intent(Settings.ACTION_SOUND_SETTINGS))
    }
}

/** What is wrong, and next to it the button that repairs it. */
@Composable
fun CheckRow(item: Item, requestPermission: (String) -> Unit) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Symbol(if (item.ok) R.drawable.ic_good else R.drawable.ic_warning, if (item.ok) Good else if (item.serious) Bad else Warn)
        Column(Modifier.weight(1f)) {
            Text(stringResource(if (item.ok) item.title else item.problem))
            if (!item.ok) item.detail?.let { Small(it) }
            if (!item.ok) item.text?.let { Small(stringResource(it)) }
        }
        if (!item.ok && (item.fix != null || item.permission != null || item.action != null)) FilledTonalButton({
            when {
                item.action != null -> item.action(context)
                item.permission != null -> requestPermission(item.permission)
                else -> open(context, item.fix!!)
            }
        }) { Text(stringResource(R.string.fix)) }
    }
}

@Composable
fun CheckScreen(state: UiState, client: Client, requestPermission: (String) -> Unit) {
    val context = LocalContext.current
    var round by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); round++ } } // settings change outside of the app
    val items = remember(round, state) { checks(context, state) }
    Section {
        items.forEach { item ->
            CheckRow(item, requestPermission)
        }
    }
    // Android does not tell apps about these.
    val manual = buildList {
        if (Build.MANUFACTURER.equals("samsung", true)) {
            add(R.string.check_samsung to R.string.check_samsung_text)
            add(R.string.check_samsung_restart to R.string.check_samsung_restart_text)
        }
        add(R.string.check_restart to R.string.check_restart_text)
        add(R.string.check_play to R.string.check_play_text)
    }
    val stored = remember { context.getSharedPreferences("ui", Context.MODE_PRIVATE) }
    Section(stringResource(R.string.check_manual)) {
        manual.forEach { (title, text) ->
            val key = context.resources.getResourceEntryName(title)
            var done by remember { mutableStateOf(stored.getBoolean(key, false)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(done, { done = it; stored.edit().putBoolean(key, it).apply() })
                Column(Modifier.padding(start = 4.dp)) {
                    Text(stringResource(title))
                    Small(stringResource(text))
                }
            }
        }
    }
    if (state.role == Role.PARENT) Button({ client.send(Command.TestAlarm(true)) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.test_alarm)) }
}

fun open(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_SETTINGS))
    } catch (_: SecurityException) {
        context.startActivity(Intent(Settings.ACTION_SETTINGS))
    }
}
