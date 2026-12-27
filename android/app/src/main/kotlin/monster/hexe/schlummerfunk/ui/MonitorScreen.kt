package monster.hexe.schlummerfunk.ui

import android.provider.OpenableColumns
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Date
import kotlinx.coroutines.delay
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.BabyState
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.Playback
import monster.hexe.schlummerfunk.common.Route
import monster.hexe.schlummerfunk.common.Settings
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.monitor.MonitorService
import monster.hexe.schlummerfunk.protocol.AlarmReason
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.NoiseGate
import monster.hexe.schlummerfunk.protocol.SoundKind
import monster.hexe.schlummerfunk.protocol.Want
import monster.hexe.schlummerfunk.protocol.findWebLink

@Composable
fun routeText(route: Route) = stringResource(when (route) {
    Route.NONE -> R.string.route_none
    Route.LOCAL -> R.string.route_local
    Route.DIRECT -> R.string.route_direct
    Route.RELAY -> R.string.route_relay
    Route.BACKUP -> R.string.route_backup
})

fun healthColor(health: LinkHealth) = when (health) {
    LinkHealth.OK -> Good
    LinkHealth.WAITING, LinkHealth.WARNING -> Warn
    LinkHealth.LOST -> Bad
}

@Composable
fun ServerLine(state: UiState) {
    when (state.serverConnected) {
        true -> Small(stringResource(R.string.server_ok) + if (state.relayAvailable) " · " + stringResource(R.string.relay_ok) else "")
        false -> Small(stringResource(R.string.server_off), Warn)
        null -> {}
    }
    if (state.relayPaused) Small(stringResource(R.string.relay_paused), Warn)
    if (state.relayKeyRejected) Small(stringResource(R.string.relay_rejected), Bad)
    if (state.relayMissing && !state.relayPaused) Small(stringResource(R.string.relay_missing), Warn)
}

@Composable
fun BabyPhoneView(state: UiState) = Panel {
    val good = state.micOk && (state.listeners.any { !it.viewer } || state.alone)
    Orb(if (!state.micOk) Bad else if (good) Good else Warn, state.micLevel, false) {
        Symbol(if (state.micOk) R.drawable.ic_mic else R.drawable.ic_warning, if (!state.micOk) Bad else if (good) Good else Warn, 36.dp)
        Text(stringResource(when {
            !state.micOk -> R.string.status_mic_failed
            state.alone -> R.string.baby_alone
            good -> R.string.baby_heard
            else -> R.string.baby_nobody
        }), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
    state.listeners.forEach { l ->
        val extra = listOfNotNull(routeText(l.route), stringResource(R.string.watching).takeIf { l.watching }, stringResource(R.string.speaks).takeIf { l.talking })
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Symbol(if (l.viewer) R.drawable.ic_video else R.drawable.ic_headphones, if (l.viewer) MaterialTheme.colorScheme.onSurfaceVariant else Good)
            Column { Text(l.name); Small(extra.joinToString(" · ")) }
        }
    }
    if (state.cameraOn) Notice(R.drawable.ic_video, stringResource(R.string.camera_on), Warn)
    if (state.hot) Notice(R.drawable.ic_warning, stringResource(R.string.hot), Bad)
    ServerLine(state)
}

@Composable
private fun Notice(icon: Int, text: String, color: Color) =
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) { Symbol(icon, color); Text(text, color = color) }

@Composable
fun ParentPhoneView(state: UiState, client: Client, requestMic: () -> Boolean) {
    val context = LocalContext.current
    if (state.problems.isNotEmpty()) Panel(if (state.problems.any { it.reason.urgent }) Color(0xFF4A1D22) else Color(0xFF3D321A)) {
        state.problems.forEach { p ->
            val baby = state.babies.find { it.id == p.source }
            val name = baby?.name
            Notice(R.drawable.ic_warning, (if (name != null) "$name: " else "") + stringResource(MonitorService.alarmText(p.reason, baby?.fault)), if (p.reason.urgent) Bad else Warn)
            if (p.reason == AlarmReason.MUTED) FilledTonalButton({ raiseVolume(context) }) { Text(stringResource(R.string.louder)) }
            if (p.reason == AlarmReason.DISTURBED) FilledTonalButton({ open(context, android.content.Intent("android.settings.ZEN_MODE_SETTINGS")) }) { Text(stringResource(R.string.fix)) }
        }
        if (state.ringing) Button({ client.send(Command.Silence) }, Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
            Text(stringResource(R.string.silence), style = MaterialTheme.typography.titleMedium)
        }
    }
    state.babies.forEach { BabyCard(it, state.settings, state.pairs.find { p -> p.id == it.id }?.want ?: Want(), client, requestMic, if (state.babies.size > 1) 176.dp else 232.dp) }
    state.output?.let { Notice(R.drawable.ic_headphones, stringResource(R.string.output, it), Warn) }
    ServerLine(state)
}

@Composable
private fun BabyCard(baby: BabyState, settings: Settings, want: Want, client: Client, requestMic: () -> Boolean, size: Dp) = Panel {
    var more by rememberSaveable(baby.id) { mutableStateOf(false) }
    fun set(new: Want) = client.send(Command.SetWant(baby.id, new))
    val connected = baby.health == LinkHealth.OK
    /** Everything but sound needs more than the emergency path. */
    val full = connected && baby.route != Route.BACKUP
    val color = if (baby.stopped) Warn else healthColor(baby.health)
    val threshold = NoiseGate.threshold(settings.sensitivity).takeIf { !baby.talking }
    var editing by rememberSaveable(baby.id) { mutableStateOf(false) }
    if (editing) ProfileDialog(baby.name, baby.symbol, baby.photo, { editing = false }) { n, s, p -> client.send(Command.SetProfile(baby.id, n, s, p)) }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Avatar(baby.symbol, baby.photo, 48.dp, Modifier.clickable { editing = true })
        Text(baby.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        baby.battery?.let {
            val low = baby.charging != true && it <= 20
            Pill("$it %" + if (baby.charging == true) " · " + stringResource(R.string.charging) else "", if (low) Bad else MaterialTheme.colorScheme.onSurfaceVariant, R.drawable.ic_battery)
        }
    }
    val status = stringResource(if (baby.stopped) R.string.baby_stopped else when (baby.health) {
        LinkHealth.OK -> R.string.health_ok
        LinkHealth.WAITING -> R.string.health_waiting
        LinkHealth.WARNING -> R.string.health_warning
        LinkHealth.LOST -> R.string.health_lost
    })
    val limit = baby.videoLimit.takeIf { want.video && full && baby.videoAllowed }
    if (want.video && full && baby.videoAllowed && limit != 0) {
        val ratio = if (baby.videoWidth > 0 && baby.videoHeight > 0) baby.videoWidth.toFloat() / baby.videoHeight else 16f / 9
        // An old picture must not look like a quiet child.
        if (baby.pictureAge == 0) VideoView(client, baby.id, Modifier.fillMaxWidth().aspectRatio(ratio))
        else Box(Modifier.fillMaxWidth().aspectRatio(ratio).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(24.dp), Alignment.Center) {
            Notice(R.drawable.ic_warning, stringResource(R.string.video_frozen, baby.pictureAge), Warn)
        }
        LevelBar(baby.level, baby.noisy, threshold)
    } else Orb(color, baby.level, baby.noisy, threshold, size) {
        if (connected) Quiet(baby) else {
            Symbol(if (baby.health == LinkHealth.LOST) R.drawable.ic_warning else R.drawable.ic_status, color, 36.dp)
            Text(status, Modifier.padding(top = 8.dp), color = color, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            if (baby.secondsSilent > 5) Small(stringResource(R.string.silent_for, baby.secondsSilent))
            MonitorService.faultText(baby.fault)?.let { if (baby.health != LinkHealth.WAITING) Small(stringResource(it), color) }
        }
    }
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
        if (connected) Pill("$status · ${routeText(baby.route)}", color, R.drawable.ic_good)
        LastNoise(baby)
    }
    if (limit != null && limit < 1000) Notice(R.drawable.ic_video, stringResource(if (limit == 0) R.string.video_paused else R.string.video_small), Warn)
    if (connected && !full) Notice(R.drawable.ic_warning, stringResource(R.string.backup_text), Warn)
    if (baby.outdated) Notice(R.drawable.ic_warning, stringResource(R.string.outdated), Bad)
    if (connected && baby.loud) Notice(R.drawable.ic_warning, if (baby.gaps.isEmpty()) stringResource(R.string.baby_loud) else stringResource(R.string.baby_gaps, gapsText(LocalContext.current, baby.gaps)), Warn)
    if (connected && baby.alarmAt > System.currentTimeMillis()) Notice(R.drawable.ic_history, stringResource(R.string.baby_clock, clock(baby.alarmAt)), Warn)
    if (!baby.micOk) Notice(R.drawable.ic_warning, stringResource(R.string.alarm_microphone), Bad)
    if (baby.pausedLatest > 0) Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Notice(R.drawable.ic_history, stringResource(R.string.paused, clock(baby.pausedLatest)), Warn) }
        TextButton({ client.send(Command.Pause(baby.id, false)) }) { Text(stringResource(R.string.pause_end)) }
    } else if (connected && (settings.noiseAlert || settings.playback == Playback.ALERTS)) TextButton({ client.send(Command.Pause(baby.id, true)) }, Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.pause))
    }
    TalkButton(baby, full, client, requestMic, Modifier.fillMaxWidth())
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        if (baby.videoAllowed) {
            val content: @Composable RowScope.() -> Unit = { Labelled(R.drawable.ic_video, stringResource(R.string.video)) }
            if (want.video) Button({ set(want.copy(video = false)) }, Modifier.weight(1f).heightIn(min = 48.dp), content = content)
            else OutlinedButton({ set(want.copy(video = true)) }, Modifier.weight(1f).heightIn(min = 48.dp), enabled = full, content = content)
        }
        OutlinedButton({ more = !more }, Modifier.weight(1f).heightIn(min = 48.dp)) { Labelled(if (more) R.drawable.ic_less else R.drawable.ic_more, stringResource(R.string.more)) }
    }
    if (more) {
        if (baby.sounds.isNotEmpty()) Group(R.string.heard) { HeardList(baby) }
        Group(R.string.sounds) { Sounds(baby, full, client) }
        if (baby.light != null) Group(R.string.light) { NightLight(baby, full, client) }
        Group(R.string.playback) { Sensitivity(settings, client) }
        Group(R.string.set_alarms) { AlarmTimes(settings, client) }
        Group(R.string.video) {
            if (baby.videoAllowed) {
                Toggle(stringResource(R.string.front_camera), want.camera == "front") { set(want.copy(camera = if (it) "front" else "back")) }
                Toggle(stringResource(R.string.torch), want.torch) { set(want.copy(torch = it)) }
                Toggle(stringResource(R.string.boost), want.boost) { set(want.copy(boost = it)) }
                Toggle(stringResource(R.string.motion_alert), want.motion, stringResource(R.string.motion_hint)) { set(want.copy(motion = it)) }
                if (want.motion) {
                    Small(stringResource(R.string.motion_level))
                    Choice(listOf(1 to "1", 2 to "2", 3 to "3"), want.motionLevel) { set(want.copy(motionLevel = it)) }
                }
            } else Small(stringResource(R.string.video_not_allowed))
        }
    }
}

@Composable
private fun Group(title: Int, content: @Composable () -> Unit) {
    HorizontalDivider(Modifier.padding(top = 4.dp))
    Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.secondary)
    content()
}

/** Null: unknown, or just now there was something. */
@Composable
fun quietMinutes(baby: BabyState): Int? {
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(5000); value = System.currentTimeMillis() } }
    if (baby.quietSince == 0L || baby.noisy) return null
    return ((now - baby.quietSince) / 60_000).coerceAtLeast(0).toInt().takeIf { it > 0 }
}

@Composable
fun duration(minutes: Int) = if (minutes < 60) stringResource(R.string.sound_minutes, minutes) else stringResource(R.string.hours, minutes / 60, minutes % 60)

@Composable
private fun Quiet(baby: BabyState) {
    val minutes = quietMinutes(baby)
    if (minutes == null) Text(stringResource(if (baby.noisy) R.string.noisy else R.string.not_quiet), color = if (baby.noisy) Warn else Color.Unspecified,
        style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
    else {
        Small(stringResource(R.string.quiet_for))
        Text(duration(minutes), style = MaterialTheme.typography.displaySmall, textAlign = TextAlign.Center, maxLines = 1)
    }
}

@Composable
private fun LastNoise(baby: BabyState) {
    val last = baby.sounds.lastOrNull()
    if (baby.lastNoise > 0 || last != null) Small(stringResource(R.string.last_noise, clock(maxOf(baby.lastNoise, last?.to ?: 0))) +
        if (last != null && last.to >= baby.lastNoise - 3000) " · " + soundText(last.kind) + (if (last.filtered) " " + stringResource(R.string.filtered) else "") else "")
}

@Composable
fun clock(time: Long): String = DateFormat.getTimeFormat(LocalContext.current).format(Date(time))

@Composable
private fun HeardList(baby: BabyState) {
    baby.sounds.asReversed().forEach {
        Small((if (clock(it.from) == clock(it.to)) clock(it.from) else clock(it.from) + " – " + clock(it.to)) + "  " + soundText(it.kind) +
            if (it.filtered) " " + stringResource(R.string.filtered) else "")
    }
}

@Composable
fun soundText(id: String): String = stringResource(when (SoundKind.of(id)) {
    SoundKind.CRY -> R.string.kind_cry
    SoundKind.VOICE -> R.string.kind_voice
    SoundKind.COUGH -> R.string.kind_cough
    SoundKind.DOG -> R.string.kind_dog
    SoundKind.CAT -> R.string.kind_cat
    SoundKind.BIRD -> R.string.kind_bird
    SoundKind.TRAFFIC -> R.string.kind_traffic
    SoundKind.SIREN -> R.string.kind_siren
    SoundKind.WEATHER -> R.string.kind_weather
    SoundKind.HOUSEHOLD -> R.string.kind_household
    SoundKind.BELL -> R.string.kind_bell
    SoundKind.MUSIC -> R.string.kind_music
    SoundKind.DOOR -> R.string.kind_door
    SoundKind.BANG -> R.string.kind_bang
    SoundKind.SMOKE_ALARM -> R.string.kind_smoke
    SoundKind.UNKNOWN, null -> R.string.kind_unknown
})

/** The mark in the level bar shows the same limit. */
@Composable
fun Sensitivity(settings: Settings, client: Client) {
    fun save(change: (Settings) -> Settings) = client.send(Command.Save(change(client.state.value.settings)))
    val sensitivity = stringResource(R.string.sensitivity)
    Slide({ "$sensitivity: $it" }, settings.sensitivity, 0..100, 5) { v -> save { it.copy(sensitivity = v) } }
    Toggle(stringResource(R.string.filter), settings.filterOthers, stringResource(R.string.filter_text)) { v -> save { it.copy(filterOthers = v) } }
    Toggle(stringResource(R.string.quiet_later), settings.quietLater, stringResource(R.string.quiet_later_text)) { v -> save { it.copy(quietLater = v) } }
}

@Composable
private fun TalkButton(baby: BabyState, enabled: Boolean, client: Client, requestMic: () -> Boolean, modifier: Modifier) {
    val color = if (baby.talking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer
    Row(modifier.heightIn(min = 72.dp).clip(RoundedCornerShape(36.dp)).background(if (enabled) color else MaterialTheme.colorScheme.surfaceVariant)
        .pointerInput(baby.id, enabled) {
            if (enabled) awaitEachGesture {
                awaitFirstDown().consume()
                if (requestMic()) {
                    client.send(Command.Talk(baby.id, true))
                    try {
                        // A finger never lies quite still: keep the page from scrolling, which would end the talk.
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    } finally { client.send(Command.Talk(baby.id, false)) }
                }
            }
        }, Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        val on = if (baby.talking) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = if (enabled) 1f else 0.5f)
        Symbol(R.drawable.ic_mic, on, 26.dp)
        Text(stringResource(if (baby.talking) R.string.talking else R.string.talk), color = on, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun NightLight(baby: BabyState, enabled: Boolean, client: Client) {
    var percent by rememberSaveable { mutableIntStateOf(30) }
    var minutes by rememberSaveable { mutableIntStateOf(30) }
    val on = (baby.light ?: 0) > 0
    fun set() = client.send(Command.Light(baby.id, percent, minutes))
    Toggle(stringResource(R.string.light_on), on, stringResource(R.string.light_text), enabled) { if (it) set() else client.send(Command.Light(baby.id, 0, 0)) }
    val label = stringResource(R.string.light_brightness)
    Slide({ "$label $it %" }, percent, 5..100, 5) { percent = it; if (on) set() }
    Minutes(minutes) { minutes = it; if (on) set() }
    if (on && baby.lightHidden) Small(stringResource(R.string.light_hidden), Warn)
}

@Composable
private fun Sounds(baby: BabyState, enabled: Boolean, client: Client) {
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf("white") }
    var volume by rememberSaveable { mutableIntStateOf(40) }
    var minutes by rememberSaveable { mutableIntStateOf(30) }
    var link by rememberSaveable { mutableStateOf("") }
    val files = baby.files.orEmpty()
    // The name of a stored file is "file:" and its id.
    val file = name.removePrefix("file:").takeIf { name.startsWith("file:") }.orEmpty()
    fun play() = client.send(Command.Sound(baby.id, true, if (file.isEmpty()) name else "file", volume, minutes, file, findWebLink(link).orEmpty().takeIf { name == "link" }.orEmpty()))
    Choice(listOfNotNull("white" to stringResource(R.string.sound_white), "pink" to stringResource(R.string.sound_pink),
        "brown" to stringResource(R.string.sound_brown), ("file" to stringResource(R.string.sound_file)).takeIf { baby.hasSoundFile }) +
        files.map { "file:" + it.id to "♪ " + it.name.take(30) } +
        (if (baby.files != null) listOf("app" to stringResource(R.string.sound_app), "link" to stringResource(R.string.sound_link)) else emptyList()), name) {
        name = it
        if (baby.soundOn && it != "link") play()
    }
    if (name == "app") Small(stringResource(R.string.sound_app_text))
    if (name == "link") OutlinedTextField(link, { link = it.take(2000) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.sound_link_title)) },
        supportingText = { Text(stringResource(R.string.sound_link_text)) }, singleLine = true, isError = link.isNotEmpty() && findWebLink(link) == null)
    val label = stringResource(R.string.sound_volume)
    Slide({ "$label $it %" }, volume, 5..100, 5) { volume = it; if (baby.soundOn && name != "link") play() }
    Minutes(minutes) {
        minutes = it
        if (baby.soundOn && name != "link") play()
    }
    if (baby.soundFailed) Small(stringResource(if (name == "app" || name == "link") R.string.sound_app_failed else R.string.sound_failed), Bad)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (baby.soundOn) OutlinedButton({ client.send(Command.Sound(baby.id, false, name, volume, minutes)) }) { Text(stringResource(R.string.stop)) }
        if (!baby.soundOn || name == "link") Button({ play() }, enabled = enabled && (name != "link" || findWebLink(link) != null)) { Text(stringResource(R.string.play)) }
        if (baby.soundOn && name == "app") OutlinedButton({ client.send(Command.Sound(baby.id, true, "next", volume, minutes)) }) { Text(stringResource(R.string.sound_next)) }
    }
    Small(stringResource(R.string.sound_hint))
    if (baby.files == null) return
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val title = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "?"
            client.send(Command.SendFile(baby.id, uri.toString(), title))
        }
    }
    val sending = baby.sending
    if (sending != null && sending >= 0) Text(stringResource(R.string.sound_sending, sending))
    else Row {
        TextButton({ pick.launch(arrayOf("audio/*")) }, enabled = enabled) { Text(stringResource(R.string.sound_send)) }
        if (file.isNotEmpty()) TextButton({ client.send(Command.DeleteFile(baby.id, file)); name = "white" }, enabled = enabled) { Text(stringResource(R.string.remove)) }
    }
    if (sending == -1) Small(stringResource(R.string.sound_send_failed), Bad)
}
