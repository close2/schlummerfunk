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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
                LaunchedEffect(state.loaded, state.ringing) { if (state.loaded && !state.ringing) { delay(500); finish() } }
                val urgent = state.problems.any { it.reason.urgent }
                Column(Modifier.fillMaxSize().then(if (urgent) Modifier.background(Color(0xFF5E1B1E)) else Modifier.nightSky()).safeDrawingPadding(),
                    Arrangement.spacedBy(24.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                    Symbol(R.drawable.ic_warning, if (urgent) Color.White else Warn, 72.dp)
                    state.problems.forEach { p ->
                        val baby = state.babies.find { it.id == p.source }
                        val name = baby?.name
                        Text((if (name != null) "$name\n" else "") + stringResource(MonitorService.alarmText(p.reason, baby?.fault)),
                            style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(horizontal = 24.dp), textAlign = TextAlign.Center, color = Color.White)
                    }
                    Button({ client.send(Command.Silence) }, Modifier.fillMaxWidth(0.8f).heightIn(min = 96.dp)) {
                        Text(stringResource(R.string.silence), style = MaterialTheme.typography.headlineSmall)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
    }

    override fun onStop() {
        super.onStop()
        visible = false
        if (!isChangingConfigurations && !MainActivity.visible) client.state.value.pairs.filter { it.want.video }
            .forEach { client.send(Command.SetWant(it.id, it.want.copy(video = false))) }
    }

    override fun onDestroy() {
        client.unbind()
        super.onDestroy()
    }

    companion object {
        @Volatile var visible = false
    }
}
