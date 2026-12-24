package monster.hexe.schlummerfunk.ui

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Date
import kotlinx.coroutines.delay
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.BabyState
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.Route
import monster.hexe.schlummerfunk.common.Settings
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.monitor.MonitorService
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.NoiseGate
import monster.hexe.schlummerfunk.protocol.SoundKind
import monster.hexe.schlummerfunk.protocol.Want

@Composable
fun routeText(route: Route) = stringResource(when (route) {
    Route.NONE -> R.string.route_none
    Route.LOCAL -> R.string.route_local
    Route.DIRECT -> R.string.route_direct
    Route.RELAY -> R.string.route_relay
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
    if (state.relayKeyRejected) Small(stringResource(R.string.relay_rejected), Bad)
}

@Composable
fun BabyPhoneView(state: UiState) {
    Section(stringResource(R.string.baby_listeners)) {
        if (state.listeners.isEmpty()) Text(stringResource(R.string.baby_nobody), color = Warn)
        state.listeners.forEach { l ->
            val extra = listOfNotNull(routeText(l.route), stringResource(R.string.watching).takeIf { l.watching }, stringResource(R.string.speaks).takeIf { l.talking })
            Text(l.name + " · " + extra.joinToString(" · "), color = Good)
        }
        state.micLevel?.let { LevelBar(it, false) }
        if (!state.micOk) Text(stringResource(R.string.status_mic_failed), color = Bad)
        if (state.cameraOn) Text(stringResource(R.string.camera_on), color = Warn)
        if (state.hot) Text(stringResource(R.string.hot), color = Bad)
        ServerLine(state)
    }
}

@Composable
fun ParentPhoneView(state: UiState, client: Client, requestMic: () -> Boolean) {
    if (state.problems.isNotEmpty()) Section {
        state.problems.forEach { p ->
            val name = state.babies.find { it.id == p.source }?.name
            Text((if (name != null) "$name: " else "") + stringResource(MonitorService.alarmText(p.reason)), color = Bad)
        }
        if (state.ringing) Button({ client.send(Command.Silence) }, Modifier.fillMaxWidth().heightIn(min = 64.dp)) { Text(stringResource(R.string.silence)) }
    }
    state.babies.forEach { BabyCard(it, state.settings, state.pairs.find { p -> p.id == it.id }?.want ?: Want(), client, requestMic) }
    ServerLine(state)
}

@Composable
private fun BabyCard(baby: BabyState, settings: Settings, want: Want, client: Client, requestMic: () -> Boolean) {
    var more by rememberSaveable(baby.id) { mutableStateOf(false) }
    fun set(new: Want) = client.send(Command.SetWant(baby.id, new))
    Section(baby.name) {
        val status = stringResource(when (baby.health) {
            LinkHealth.OK -> R.string.health_ok
            LinkHealth.WAITING -> R.string.health_waiting
            LinkHealth.WARNING -> R.string.health_warning
            LinkHealth.LOST -> R.string.health_lost
        })
        Text(if (baby.health == LinkHealth.OK) "$status · ${routeText(baby.route)}" else status, color = healthColor(baby.health),
            style = MaterialTheme.typography.titleLarge)
        if (baby.health != LinkHealth.OK && baby.secondsSilent > 5) Small(stringResource(R.string.silent_for, baby.secondsSilent))
        if (baby.stopped) Text(stringResource(R.string.baby_stopped), color = Warn)
        if (baby.outdated) Text(stringResource(R.string.outdated), color = Bad)
        LevelBar(baby.level, baby.noisy, NoiseGate.threshold(settings.sensitivity).takeIf { !baby.talking })
        QuietTime(baby)
        if (!baby.micOk) Text(stringResource(R.string.alarm_microphone), color = Bad)
        baby.battery?.let {
            Small(stringResource(R.string.battery, it) + if (baby.charging == true) " · " + stringResource(R.string.charging) else "",
                if (baby.charging != true && it <= 20) Bad else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (want.video && baby.health == LinkHealth.OK && baby.videoAllowed) {
            val ratio = if (baby.videoWidth > 0 && baby.videoHeight > 0) baby.videoWidth.toFloat() / baby.videoHeight else 16f / 9
            VideoView(client, baby.id, Modifier.fillMaxWidth().aspectRatio(ratio))
        }
        val connected = baby.health == LinkHealth.OK
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TalkButton(baby, connected, client, requestMic, Modifier.weight(1f))
            if (baby.videoAllowed) OutlinedButton({ set(want.copy(video = !want.video)) }, enabled = connected || want.video) {
                Text(stringResource(R.string.video) + if (want.video) " ✕" else "")
            }
            TextButton({ more = !more }) { Text(if (more) "▲" else "▼") }
        }
        if (more) {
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
            Sensitivity(settings, client)
            if (baby.sounds.isNotEmpty()) HeardList(baby)
            Sounds(baby, connected, client)
        }
    }
}

@Composable
private fun QuietTime(baby: BabyState) {
    if (baby.quietSince == 0L) return
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(5000); value = System.currentTimeMillis() } }
    val minutes = ((now - baby.quietSince) / 60_000).coerceAtLeast(0).toInt()
    Text(when {
        baby.noisy || minutes == 0 -> stringResource(R.string.not_quiet)
        minutes < 60 -> stringResource(R.string.quiet_minutes, minutes)
        else -> stringResource(R.string.quiet_hours, minutes / 60, minutes % 60)
    }, style = MaterialTheme.typography.titleMedium)
    val last = baby.sounds.lastOrNull()
    if (baby.lastNoise > 0 || last != null) Small(stringResource(R.string.last_noise, clock(maxOf(baby.lastNoise, last?.to ?: 0))) +
        if (last != null && last.to >= baby.lastNoise - 3000) " · " + soundText(last.kind) + (if (last.filtered) " " + stringResource(R.string.filtered) else "") else "")
}

@Composable
fun clock(time: Long): String = DateFormat.getTimeFormat(LocalContext.current).format(Date(time))

@Composable
private fun HeardList(baby: BabyState) {
    Text(stringResource(R.string.heard))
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
    val sensitivity = stringResource(R.string.sensitivity)
    Slide({ "$sensitivity: $it" }, settings.sensitivity, 0..100, 5) { client.send(Command.Save(settings.copy(sensitivity = it))) }
    Toggle(stringResource(R.string.filter), settings.filterOthers, stringResource(R.string.filter_text)) { client.send(Command.Save(settings.copy(filterOthers = it))) }
}

@Composable
private fun TalkButton(baby: BabyState, enabled: Boolean, client: Client, requestMic: () -> Boolean, modifier: Modifier) {
    val color = if (baby.talking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer
    Box(modifier.heightIn(min = 64.dp).clip(RoundedCornerShape(32.dp)).background(if (enabled) color else MaterialTheme.colorScheme.surfaceVariant)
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
        }, contentAlignment = Alignment.Center) {
        Text(stringResource(if (baby.talking) R.string.talking else R.string.talk),
            color = if (baby.talking) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

@Composable
private fun Sounds(baby: BabyState, enabled: Boolean, client: Client) {
    var name by rememberSaveable { mutableStateOf("white") }
    var volume by rememberSaveable { mutableIntStateOf(40) }
    var minutes by rememberSaveable { mutableIntStateOf(30) }
    fun play() = client.send(Command.Sound(baby.id, true, name, volume, minutes))
    Text(stringResource(R.string.sounds))
    Choice(listOfNotNull("white" to stringResource(R.string.sound_white), "pink" to stringResource(R.string.sound_pink),
        "brown" to stringResource(R.string.sound_brown), ("file" to stringResource(R.string.sound_file)).takeIf { baby.hasSoundFile }), name) {
        name = it
        if (baby.soundOn) play()
    }
    val label = stringResource(R.string.sound_volume)
    Slide({ "$label $it %" }, volume, 5..100, 5) { volume = it; if (baby.soundOn) play() }
    Choice(listOf(15, 30, 60, 0).map { it to if (it == 0) stringResource(R.string.sound_endless) else stringResource(R.string.sound_minutes, it) }, minutes) {
        minutes = it
        if (baby.soundOn) play()
    }
    if (baby.soundOn) OutlinedButton({ client.send(Command.Sound(baby.id, false, name, volume, minutes)) }) { Text(stringResource(R.string.stop)) }
    else Button({ play() }, enabled = enabled) { Text(stringResource(R.string.play)) }
}
