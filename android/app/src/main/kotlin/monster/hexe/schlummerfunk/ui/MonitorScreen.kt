package monster.hexe.schlummerfunk.ui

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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.BabyState
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.Route
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.monitor.MonitorService
import monster.hexe.schlummerfunk.protocol.LinkHealth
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
    state.babies.forEach { BabyCard(it, state.pairs.find { p -> p.id == it.id }?.want ?: Want(), client, requestMic) }
    ServerLine(state)
}

@Composable
private fun BabyCard(baby: BabyState, want: Want, client: Client, requestMic: () -> Boolean) {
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
        LevelBar(baby.level, baby.noisy)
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
            Sounds(baby, connected, client)
        }
    }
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
