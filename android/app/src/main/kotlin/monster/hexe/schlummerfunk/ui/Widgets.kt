package monster.hexe.schlummerfunk.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt
import monster.hexe.schlummerfunk.R

@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            title?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            content()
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

@Composable
fun <T> Choice(options: List<Pair<T, String>>, selected: T, choose: (T) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, text) -> FilterChip(value == selected, { choose(value) }, { Text(text) }) }
    }
}

@Composable
fun LevelBar(db: Float, noisy: Boolean, threshold: Float? = null) {
    // -70 dBFS is a quiet room, -10 is screaming next to the phone.
    fun part(db: Float) = ((db + 70) / 60).coerceIn(0f, 1f)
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
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = client.setSurface(id, h.surface)
            override fun surfaceDestroyed(h: SurfaceHolder) = client.setSurface(id, null)
        })
    }
}, modifier)
