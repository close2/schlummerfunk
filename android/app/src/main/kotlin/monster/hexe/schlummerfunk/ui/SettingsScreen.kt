package monster.hexe.schlummerfunk.ui

import android.content.Intent
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.Home
import monster.hexe.schlummerfunk.common.LogEntry
import monster.hexe.schlummerfunk.common.LogKind
import monster.hexe.schlummerfunk.common.Playback
import monster.hexe.schlummerfunk.common.Settings
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.monitor.Quiet
import monster.hexe.schlummerfunk.protocol.Broker
import monster.hexe.schlummerfunk.protocol.Mqtt
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.Webhook
import monster.hexe.schlummerfunk.protocol.isServerUrl

/** Saves while typing, with a short pause, and only valid values. */
@Composable
fun Field(title: String, value: String, text: String? = null, valid: (String) -> Boolean = { true }, error: String = "", save: (String) -> Unit) {
    var typed by remember { mutableStateOf(value) }
    var lastValue by remember { mutableStateOf(value) }
    var lastSent by remember { mutableStateOf(value) }
    if (value != lastValue) {
        lastValue = value
        if (value != lastSent) {
            lastSent = value
            typed = value
        }
    }
    val currentSave by rememberUpdatedState(save)
    val currentValid by rememberUpdatedState(valid)
    fun flush() {
        val trimmed = typed.trim()
        if (trimmed != lastSent && currentValid(trimmed)) {
            lastSent = trimmed
            currentSave(trimmed)
        }
    }
    LaunchedEffect(typed) { delay(600); flush() }
    DisposableEffect(Unit) { onDispose { flush() } }
    OutlinedTextField(typed, { typed = it.take(300) }, Modifier.fillMaxWidth(), label = { Text(title) }, singleLine = true, isError = !valid(typed.trim()),
        supportingText = { Text(if (valid(typed.trim())) text.orEmpty() else error) })
}

@Composable
fun SettingsScreen(state: UiState, client: Client, requestPermission: (String) -> Unit = {}, reach: () -> Unit) {
    val s = state.settings
    fun save(change: (Settings) -> Settings) = client.send(Command.Save(change(client.state.value.settings)))
    val context = LocalContext.current
    if (state.role == Role.PARENT) {
        Section(stringResource(R.string.playback)) {
            Choice(listOf(Playback.CONTINUOUS to stringResource(R.string.playback_continuous), Playback.NOISE to stringResource(R.string.playback_noise),
                Playback.ALERTS to stringResource(R.string.playback_alerts)), s.playback) { v -> save { it.copy(playback = v) } }
            Sensitivity(s, client)
            Slide({ stringResource(R.string.gain, it) }, s.gainPercent, 50..800, 50) { v -> save { it.copy(gainPercent = v) } }
            Toggle(stringResource(R.string.noise_alert), s.noiseAlert || s.playback == Playback.ALERTS, enabled = s.playback != Playback.ALERTS) { v -> save { it.copy(noiseAlert = v) } }
        }
        Section(stringResource(R.string.set_alarms)) {
            AlarmTimes(s, client)
            Slide({ stringResource(R.string.alarm_volume, it) }, s.alarmVolume, 10..100, 10) { v -> save { it.copy(alarmVolume = v) } }
            TextButton({ client.send(Command.TestAlarm(true)) }) { Text(stringResource(R.string.test_alarm)) }
            Toggle(stringResource(R.string.watchdog), s.watchdog) { v -> save { it.copy(watchdog = v) } }
            Toggle(stringResource(R.string.force_speaker), s.forceSpeaker, stringResource(R.string.force_speaker_text)) { v -> save { it.copy(forceSpeaker = v) } }
        }
    }
    Section {
        Toggle(stringResource(R.string.night_screen), s.nightScreen, stringResource(R.string.night_screen_text)) { v -> save { it.copy(nightScreen = v) } }
        if (state.role == Role.PARENT && s.nightScreen) Toggle(stringResource(R.string.brighten), s.brighten, stringResource(R.string.brighten_text)) { v -> save { it.copy(brighten = v) } }
        if (state.role == Role.BABY) {
            Toggle(stringResource(R.string.quiet_phone), s.quietPhone, stringResource(R.string.quiet_phone_text)) { v ->
                save { it.copy(quietPhone = v) }
                if (v && !context.getSystemService(android.app.NotificationManager::class.java).isNotificationPolicyAccessGranted)
                    open(context, Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            }
            val profile = remember(state) { Quiet.page(context) }
            if (s.quietPhone && profile != null) TextButton({ open(context, profile) }) { Text(stringResource(R.string.zen_edit)) }
            Toggle(stringResource(R.string.allow_video), s.allowVideo) { v ->
                save { it.copy(allowVideo = v) }
                if (v && context.checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                    requestPermission(android.Manifest.permission.CAMERA)
            }
            val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "?"
                    save { it.copy(soundFile = uri.toString(), soundFileName = name) }
                }
            }
            Text(stringResource(R.string.sound_file_set, s.soundFileName.ifEmpty { stringResource(R.string.sound_file_none) }))
            TextButton({ pick.launch(arrayOf("audio/*")) }) { Text(stringResource(R.string.choose)) }
            // Android lets an app open another one from the background only with this permission.
            val may by produceState(android.provider.Settings.canDrawOverlays(context)) { while (true) { delay(1000); value = android.provider.Settings.canDrawOverlays(context) } }
            Toggle(stringResource(R.string.allow_links), may, stringResource(R.string.allow_links_text)) {
                open(context, Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + context.packageName)))
            }
        }
        Toggle(stringResource(R.string.check_updates), s.checkUpdates) { v -> save { it.copy(checkUpdates = v) } }
        Field(stringResource(R.string.device_name), s.deviceName, valid = { it.isNotEmpty() }) { v -> save { it.copy(deviceName = v.take(40)) } }
    }
    Section(stringResource(R.string.reach)) {
        Small(stringResource(if (state.role == Role.BABY) R.string.reach_baby else R.string.reach_parent))
        TextButton(reach) { Text(stringResource(R.string.reach_open)) }
    }
    SmartHomeSection(state, client)
    Section(stringResource(R.string.network)) {
        Toggle(stringResource(R.string.force_wifi), s.forceWifi, stringResource(R.string.force_wifi_text)) { v -> save { it.copy(forceWifi = v) } }
        if (state.role == Role.BABY) {
            Toggle(stringResource(R.string.open_ports), s.openPorts, stringResource(R.string.open_ports_text)) { v -> save { it.copy(openPorts = v) } }
            Field(stringResource(R.string.server), s.server, stringResource(R.string.server_text), ::isServerUrl, stringResource(R.string.server_invalid)) { v -> save { it.copy(server = v) } }
        }
        Field(stringResource(R.string.relay_key), s.relayKey, stringResource(R.string.relay_key_text),
            { it.isEmpty() || it.length >= 16 }, stringResource(R.string.relay_key_invalid)) { v -> save { it.copy(relayKey = v) } }
        ServerLine(state)
    }
    Section {
        TextButton({
            val dir = File(context.filesDir, "report")
            val files = listOf("report-old.txt", "report.txt").map { File(dir, it) }.filter { it.exists() }
            val uris = ArrayList(files.map { FileProvider.getUriForFile(context, context.packageName + ".files", it) })
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
        }) { Text(stringResource(R.string.report)) }
        Small(stringResource(R.string.report_text))
        Small("schlummerfunk " + monster.hexe.schlummerfunk.BuildConfig.VERSION_NAME)
    }
}

@Composable
private fun SmartHomeSection(state: UiState, client: Client) = Section(stringResource(R.string.home)) {
    val home = state.settings.home
    fun save(change: (Home) -> Home) = client.state.value.settings.let { client.send(Command.Save(it.copy(home = change(it.home)))) }
    Toggle(stringResource(R.string.home_on), home.on, stringResource(R.string.home_text)) { on -> save { it.copy(on = on) } }
    if (!home.on) return@Section
    val invalid = stringResource(R.string.invalid)
    Field(stringResource(R.string.home_broker), home.broker, stringResource(R.string.home_broker_text), { it.isEmpty() || Broker.parse(it) != null }, invalid) { t -> save { it.copy(broker = t) } }
    if (home.broker.isNotEmpty()) {
        Field(stringResource(R.string.home_user), home.user) { t -> save { it.copy(user = t) } }
        Secret(stringResource(R.string.home_password), home.password) { t -> save { it.copy(password = t) } }
        when (state.homeBroker) {
            Mqtt.State.CONNECTED -> Small(stringResource(R.string.home_connected), Good)
            Mqtt.State.REFUSED -> Small(stringResource(R.string.home_refused), Bad)
            Mqtt.State.UNREACHABLE -> Small(stringResource(R.string.home_unreachable), Warn)
            Mqtt.State.CONNECTING -> Small(stringResource(R.string.home_connecting))
            null -> if (!state.running) Small(stringResource(R.string.home_later))
        }
    }
    Field(stringResource(R.string.home_webhook), home.webhook, stringResource(R.string.home_webhook_text), { it.isEmpty() || Webhook.isUrl(it) }, invalid) { t -> save { it.copy(webhook = t) } }
    if (home.webhook.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton({ client.send(Command.TestHome) }) { Text(stringResource(R.string.reach_test)) }
        state.homeWebhook?.let { Small(stringResource(if (it) R.string.reach_sent else R.string.reach_failed), if (it) Good else Bad) }
    }
    if (state.role == Role.BABY) Sensitivity(state.settings, client)
}

/** After how long without connection the parents are told. */
@Composable
fun AlarmTimes(s: Settings, client: Client) {
    Slide({ stringResource(R.string.alarm_after, it) }, s.alarmSeconds, 15..300, 5) { client.send(Command.Save(client.state.value.settings.copy(alarmSeconds = it))) }
    Slide({ stringResource(R.string.warn_after, it) }, s.warnSeconds, 5..60, 5) { client.send(Command.Save(client.state.value.settings.copy(warnSeconds = it))) }
}

fun logText(kind: LogKind): Int = when (kind) {
    LogKind.STARTED -> R.string.log_started
    LogKind.STOPPED -> R.string.log_stopped
    LogKind.CONNECTED -> R.string.log_connected
    LogKind.LOST -> R.string.log_lost
    LogKind.RESTORED -> R.string.log_restored
    LogKind.NOISE -> R.string.log_noise
    LogKind.MOTION -> R.string.log_motion
    LogKind.MIC_FAILED -> R.string.log_mic_failed
    LogKind.BABY_BATTERY -> R.string.log_baby_battery
    LogKind.PARENT_BATTERY -> R.string.log_parent_battery
    LogKind.UNPLUGGED -> R.string.log_unplugged
    LogKind.HOT -> R.string.log_hot
    LogKind.WATCHDOG -> R.string.log_watchdog
    LogKind.LISTENING -> R.string.log_listening
    LogKind.LEFT -> R.string.log_left
    LogKind.WATCHING -> R.string.log_watching
    LogKind.VIDEO_OFF -> R.string.log_video_off
    LogKind.TALK -> R.string.log_talk
    LogKind.PAIRED -> R.string.log_paired
    LogKind.SOUND -> R.string.heard
    LogKind.NOTIFIED -> R.string.log_notified
    LogKind.NOTIFY_FAILED -> R.string.log_notify_failed
    LogKind.SOUND_FAILED -> R.string.sound_failed
    LogKind.PAUSED -> R.string.log_paused
    LogKind.PAUSE_OVER -> R.string.log_pause_over
    LogKind.LIGHT -> R.string.log_light
}

@Composable
fun LogScreen(client: Client) {
    var entries by remember { mutableStateOf<List<LogEntry>>(emptyList()) }
    LaunchedEffect(Unit) { while (true) { entries = withContext(Dispatchers.IO) { client.log() }; delay(5000) } }
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    Section {
        if (entries.isEmpty()) Text(stringResource(R.string.log_empty))
        entries.forEach { e ->
            val bad = e.kind in setOf(LogKind.LOST, LogKind.MIC_FAILED, LogKind.WATCHDOG, LogKind.HOT, LogKind.NOTIFY_FAILED)
            val what = if (e.kind != LogKind.SOUND) stringResource(logText(e.kind)) else
                soundText(e.detail.substringBefore(' ')) + if (e.detail.endsWith("filtered")) " " + stringResource(R.string.filtered) else ""
            Text(what + (if (e.kind == LogKind.NOTIFIED || e.kind == LogKind.NOTIFY_FAILED) " · " + (if (e.detail == "CALL") stringResource(R.string.reach_call) else if (e.detail == "WHATSAPP") "WhatsApp" else e.detail.lowercase().replaceFirstChar { it.uppercase() }) else "") + if (e.who.isEmpty()) "" else " · ${e.who}", color = if (bad) Bad else androidx.compose.ui.graphics.Color.Unspecified)
            Small(format.format(Date(e.time)))
        }
    }
}
