package monster.hexe.schlummerfunk.ui

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.monitor.MonitorService
import monster.hexe.schlummerfunk.protocol.AlarmReason

/** Wakes the screen, also on the lock screen. The sound comes from the monitoring process. */
class AlarmActivity : ComponentActivity() {
    private lateinit var client: Client

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        client = Client(applicationContext)
        client.bind()
        setContent {
            AppTheme {
                val state by client.state.collectAsState()
                var bright by remember { mutableStateOf(true) }
                // One change per second: noticeable, but slow enough for people with photosensitive epilepsy.
                LaunchedEffect(Unit) { while (true) { delay(1000); bright = !bright } }
                LaunchedEffect(state.loaded, state.ringing) { if (state.loaded && !state.ringing) { delay(500); finish() } }
                val urgent = state.problems.any { it.reason != AlarmReason.NOISE && it.reason != AlarmReason.MOTION }
                LaunchedEffect(urgent) {
                    window.attributes = window.attributes.apply { screenBrightness = if (urgent) 1f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
                }
                Column(Modifier.fillMaxSize().background(if (urgent && bright) Color(0xFFB3261E) else MaterialTheme.colorScheme.background).safeDrawingPadding(),
                    Arrangement.spacedBy(24.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                    state.problems.forEach { p ->
                        val name = state.babies.find { it.id == p.source }?.name
                        Text((if (name != null) "$name\n" else "") + stringResource(MonitorService.alarmText(p.reason)),
                            style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center, color = Color.White)
                    }
                    Button({ client.send(Command.Silence) }, Modifier.fillMaxWidth(0.8f).heightIn(min = 96.dp)) {
                        Text(stringResource(R.string.silence), style = MaterialTheme.typography.headlineSmall)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        client.unbind()
        super.onDestroy()
    }
}
