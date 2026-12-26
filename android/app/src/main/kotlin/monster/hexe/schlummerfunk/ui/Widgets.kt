package monster.hexe.schlummerfunk.ui

import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt
import monster.hexe.schlummerfunk.R

@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Panel {
            title?.let { Text(it, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.secondary) }
            content()
    }
}

@Composable
fun Panel(color: Color = MaterialTheme.colorScheme.surfaceContainer, content: @Composable ColumnScope.() -> Unit) =
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = color)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }

@Composable
fun Symbol(id: Int, color: Color = LocalContentColor.current, size: Dp = 22.dp) = Icon(painterResource(id), null, Modifier.size(size), color)

/** A button with a symbol before its text. */
@Composable
fun Labelled(icon: Int, text: String) {
    Symbol(icon, size = 20.dp)
    Text(text, Modifier.padding(start = 8.dp))
}

/** A small coloured label. */
@Composable
fun Pill(text: String, color: Color, icon: Int? = null) =
    Row(Modifier.clip(CircleShape).background(color.copy(alpha = 0.14f)).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        icon?.let { Symbol(it, color, 16.dp) }
        Text(text, color = color, style = MaterialTheme.typography.labelLarge)
    }

/** -70 dBFS is a quiet room, -10 is screaming next to the phone. */
private fun part(db: Float) = ((db + 70) / 60).coerceIn(0f, 1f)

/**
 * The state of one phone at a glance, also from across a dark room: the colour is the connection, the arc is the loudness,
 * the mark on it is where noise begins.
 */
@Composable
fun Orb(color: Color, db: Float?, noisy: Boolean, threshold: Float? = null, size: Dp = 220.dp, content: @Composable ColumnScope.() -> Unit) {
    val glow by animateColorAsState(color, label = "glow")
    val level by animateFloatAsState(db?.let(::part) ?: 0f, tween(180), label = "level")
    val track = MaterialTheme.colorScheme.outlineVariant
    val mark = MaterialTheme.colorScheme.onSurface
    Box(Modifier.fillMaxWidth(), Alignment.Center) {
        Box(Modifier.size(size).drawBehind {
            val r = this.size.minDimension / 2
            drawCircle(Brush.radialGradient(0f to glow.copy(alpha = 0.10f + 0.25f * level), 0.8f to glow.copy(alpha = 0.10f), 1f to Color.Transparent), r)
            val width = 10.dp.toPx()
            val box = Size(2 * r - 2 * width, 2 * r - 2 * width)
            val at = Offset(width, width)
            // Open at the bottom, like a gauge.
            drawArc(track, 135f, 270f, false, at, box, style = Stroke(width, cap = StrokeCap.Round))
            if (db != null) drawArc(if (noisy) Warn else glow, 135f, 270f * level.coerceAtLeast(0.004f), false, at, box, style = Stroke(width, cap = StrokeCap.Round))
            threshold?.let { rotate(135f + 270f * part(it) + 90f) { drawLine(mark, Offset(r, width * 0.2f), Offset(r, width * 1.8f), 3.dp.toPx(), StrokeCap.Round) } }
        }, Alignment.Center) {
            Column(Modifier.padding(horizontal = 34.dp), horizontalAlignment = Alignment.CenterHorizontally, content = content)
        }
    }
}

@Composable
fun Small(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)

@Composable
fun Toggle(title: String, on: Boolean, text: String? = null, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, enabled, Role.Switch, onValueChange = change), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title)
            text?.let { Small(it) }
        }
        Switch(on, null, enabled = enabled)
    }
}

/** Reports the value when the finger is lifted, not for every step. */
@Composable
fun Slide(title: @Composable (Int) -> String, value: Int, range: IntRange, step: Int = 1, change: (Int) -> Unit) {
    var moving by remember(value) { mutableFloatStateOf(value.toFloat()) }
    fun rounded() = ((moving / step).roundToInt() * step).coerceIn(range.first, range.last)
    Column {
        Text(title(rounded()))
        Slider(moving, { moving = it }, valueRange = range.first.toFloat()..range.last.toFloat(), onValueChangeFinished = { change(rounded()) })
    }
}

/** For how long something runs. 0: until somebody stops it. */
@Composable
fun Minutes(minutes: Int, choose: (Int) -> Unit) =
    Choice(listOf(15, 30, 60, 0).map { it to if (it == 0) stringResource(R.string.sound_endless) else stringResource(R.string.sound_minutes, it) }, minutes, choose)

@Composable
fun <T> Choice(options: List<Pair<T, String>>, selected: T, choose: (T) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, text) -> FilterChip(value == selected, { choose(value) }, { Text(text) }) }
    }
}

@Composable
fun LevelBar(db: Float, noisy: Boolean, threshold: Float? = null) {
    val part = part(db)
    Box(Modifier.fillMaxWidth().height(14.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant)) {
        Box(Modifier.fillMaxWidth(part).height(14.dp).clip(CircleShape).background(if (noisy) Warn else Good))
        // From here on it counts as noise.
        threshold?.let { Box(Modifier.fillMaxWidth(part(it)).height(14.dp), Alignment.CenterEnd) { Box(Modifier.width(3.dp).height(14.dp).background(MaterialTheme.colorScheme.onSurface)) } }
    }
}

@Composable
fun Confirm(title: String, text: String, yes: String, no: String = stringResource(R.string.cancel), onNo: () -> Unit, onYes: () -> Unit) =
    AlertDialog(onNo, { TextButton({ onYes() }) { Text(yes) } }, dismissButton = { TextButton(onNo) { Text(no) } },
        title = { Text(title) }, text = { Text(text) })

/** The picture is drawn by the monitoring process, directly onto this surface. */
@Composable
fun VideoView(client: Client, id: String, modifier: Modifier) = AndroidView({ context ->
    SurfaceView(context).apply {
        if (Build.VERSION.SDK_INT < 30) setZOrderOnTop(true) // older versions punch the hole for the picture too large
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = client.setSurface(id, h.surface)
            override fun surfaceDestroyed(h: SurfaceHolder) = client.setSurface(id, null)
        })
    }
}, modifier)
