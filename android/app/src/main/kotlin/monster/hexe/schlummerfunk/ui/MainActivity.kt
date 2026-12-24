package monster.hexe.schlummerfunk.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import monster.hexe.schlummerfunk.BuildConfig
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.PairInfo
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.monitor.MonitorService
import monster.hexe.schlummerfunk.monitor.readPower
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.Role

private enum class Screen { HOME, PAIR, SETTINGS, CHECK, LOG }

class MainActivity : ComponentActivity() {
    private lateinit var client: Client
    private var lastTouch by mutableLongStateOf(SystemClock.elapsedRealtime())
    private var resumeAsked by mutableStateOf(false)
    private var startAfterPermissions = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (startAfterPermissions) {
            startAfterPermissions = false
            start(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        client = Client(applicationContext)
        client.bind()
        if (savedInstanceState == null) onNewIntent(intent)
        setContent { AppTheme { Surface(Modifier.fillMaxSize()) { Content() } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_RESUME) resumeAsked = true
    }

    override fun onStop() {
        super.onStop()
        // Nobody is watching any more: spare camera, battery and data.
        if (!isChangingConfigurations) client.state.value.pairs.filter { it.want.video }
            .forEach { client.send(Command.SetWant(it.id, it.want.copy(video = false))) }
    }

    override fun onDestroy() {
        client.unbind()
        super.onDestroy()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        lastTouch = SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(event)
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun start(ask: Boolean) {
        val s = client.state.value
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (s.role == Role.BABY) {
                add(Manifest.permission.RECORD_AUDIO)
                if (s.settings.allowVideo) add(Manifest.permission.CAMERA)
            }
        }.filterNot(::granted)
        if (ask && wanted.isNotEmpty()) {
            startAfterPermissions = true
            permissions.launch(wanted.toTypedArray())
            return
        }
        // The check screen shows what is missing.
        if (checks(this, s).none { it.required && !it.ok }) MonitorService.start(this)
    }

    private fun requestPermission(p: String) {
        if (shouldShowRequestPermissionRationale(p) || !getPreferences(MODE_PRIVATE).getBoolean(p, false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean(p, true).apply()
            permissions.launch(arrayOf(p))
        } else open(this, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    @Composable
    private fun Content() {
        val state by client.state.collectAsState()
        var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
        var dark by remember { mutableStateOf(false) }
        var charging by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { while (true) { charging = readPower(this@MainActivity).charging; delay(3000) } }
        LaunchedEffect(state.loaded, resumeAsked) {
            if (state.loaded && resumeAsked) {
                resumeAsked = false
                if (!state.running) start(true)
            }
        }
        val night = state.running && state.settings.nightScreen && charging
        LaunchedEffect(night, lastTouch, screen) {
            if (night && screen == Screen.HOME && state.babies.none { it.videoOn && state.pairs.any { p -> p.id == it.id && p.want.video } }) {
                delay(30_000)
                dark = true
            }
        }
        LaunchedEffect(state.running, state.ringing) { if (!state.running || state.ringing) dark = false }
        DisposableEffect(night, dark) {
            if (night || dark) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.attributes = window.attributes.apply { screenBrightness = if (dark) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
            onDispose { }
        }
        if (dark) return NightScreen(state) { dark = false }

        BackHandler(screen != Screen.HOME) {
            if (screen == Screen.PAIR) client.send(Command.EndPairing)
            screen = Screen.HOME
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 640.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!state.loaded) return@Column CircularProgressIndicator()
                if (screen != Screen.HOME) Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ if (screen == Screen.PAIR) client.send(Command.EndPairing); screen = Screen.HOME }) { Text("← " + stringResource(R.string.back)) }
                    Text(stringResource(when (screen) {
                        Screen.PAIR -> if (state.role == Role.BABY) R.string.pair_add_parent else R.string.pair_add_baby
                        Screen.SETTINGS -> R.string.settings
                        Screen.CHECK -> R.string.check
                        else -> R.string.log
                    }), style = MaterialTheme.typography.titleLarge)
                }
                when (screen) {
                    Screen.HOME -> if (state.role == null) Welcome() else Home(state, { screen = it }) { dark = true }
                    Screen.PAIR -> PairScreen(state, client) { client.send(Command.EndPairing); screen = Screen.HOME }
                    Screen.SETTINGS -> SettingsScreen(state, client)
                    Screen.CHECK -> CheckScreen(state, client, ::requestPermission)
                    Screen.LOG -> LogScreen(client)
                }
            }
        }
    }

    @Composable
    private fun Welcome() {
        Text("schlummerfunk", style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.welcome))
        for ((role, title, text) in listOf(Triple(Role.BABY, R.string.role_baby, R.string.role_baby_text), Triple(Role.PARENT, R.string.role_parent, R.string.role_parent_text)))
            Section(stringResource(title)) {
                Text(stringResource(text))
                Button({ client.send(Command.SetRole(role)) }, Modifier.fillMaxWidth()) { Text(stringResource(title)) }
            }
        Small(stringResource(R.string.not_medical))
    }

    @Composable
    private fun Home(state: UiState, go: (Screen) -> Unit, darken: () -> Unit) {
        var stopping by remember { mutableStateOf(false) }
        val baby = state.role == Role.BABY
        val pairs = state.pairs.filter { it.role == state.role }
        Text(stringResource(if (baby) R.string.role_baby else R.string.role_parent), style = MaterialTheme.typography.headlineMedium)
        if (state.running) {
            if (baby) BabyPhoneView(state) else ParentPhoneView(state, client) {
                granted(Manifest.permission.RECORD_AUDIO).also { if (!it) requestPermission(Manifest.permission.RECORD_AUDIO) }
            }
            OutlinedButton(darken, Modifier.fillMaxWidth()) { Text(stringResource(R.string.dark)) }
            OutlinedButton({ stopping = true }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.stop)) }
        } else {
            if (state.settings.checkUpdates) UpdateHint()
            // Settings change outside of the app.
            val round by produceState(0) { while (true) { delay(1000); value++ } }
            val problems = remember(round, state) { checks(this, state) }.filter { !it.ok && it.title != R.string.check_connection }
            if (pairs.isNotEmpty()) Button({ if (problems.any { it.required && it.permission == null }) go(Screen.CHECK) else start(true) },
                Modifier.fillMaxWidth().heightIn(min = 72.dp)) { Text(stringResource(R.string.start), style = MaterialTheme.typography.titleLarge) }
            if (problems.isNotEmpty()) Section { problems.forEach { CheckRow(it, ::requestPermission) } }
        }
        OutlinedButton({ go(Screen.CHECK) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.check)) }
        Section(stringResource(R.string.pairs)) {
            pairs.forEach { PairRow(it) }
            Button({ go(Screen.PAIR) }) { Text(stringResource(if (baby) R.string.pair_add_parent else R.string.pair_add_baby)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton({ go(Screen.SETTINGS) }) { Text(stringResource(R.string.settings)) }
            TextButton({ go(Screen.LOG) }) { Text(stringResource(R.string.log)) }
            if (!state.running) TextButton({ client.send(Command.SetRole(null)) }) { Text(stringResource(R.string.change_role)) }
        }
        if (stopping) Confirm(stringResource(R.string.stop_question), stringResource(if (baby) R.string.stop_warning else R.string.stop_warning_parent),
            stringResource(R.string.stop), onNo = { stopping = false }) { stopping = false; client.send(Command.Stop) }
    }

    @Composable
    private fun PairRow(pair: PairInfo) {
        var removing by remember { mutableStateOf(false) }
        var renaming by remember { mutableStateOf<String?>(null) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(pair.name, Modifier.weight(1f))
            TextButton({ renaming = pair.name }) { Text(stringResource(R.string.rename)) }
            TextButton({ removing = true }) { Text(stringResource(R.string.remove)) }
        }
        if (removing) Confirm(stringResource(R.string.remove_question, pair.name), stringResource(R.string.remove_text), stringResource(R.string.remove),
            onNo = { removing = false }) { removing = false; client.send(Command.RemovePair(pair.id)) }
        renaming?.let { text ->
            AlertDialog({ renaming = null }, { TextButton({ client.send(Command.RenamePair(pair.id, text)); renaming = null }) { Text(stringResource(R.string.ok)) } },
                dismissButton = { TextButton({ renaming = null }) { Text(stringResource(R.string.cancel)) } },
                text = { OutlinedTextField(text, { renaming = it.take(40) }, singleLine = true) })
        }
    }

    @Composable
    private fun UpdateHint() {
        var newer by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) { newer = withContext(Dispatchers.IO) { newerVersion() } }
        newer?.let {
            Section {
                Text(stringResource(R.string.update_available, it))
                Button({ open(this@MainActivity, Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES))) }) { Text(stringResource(R.string.open)) }
            }
        }
    }

    /** Black, but visible: Android neither dozes nor regards the phone as unused. */
    @Composable
    private fun NightScreen(state: UiState, wake: () -> Unit) {
        var x by remember { mutableFloatStateOf(0f) }
        var y by remember { mutableFloatStateOf(0f) }
        // Moves so that the text does not burn into the screen.
        LaunchedEffect(Unit) { while (true) { x = Random.nextFloat() - 0.5f; y = Random.nextFloat() - 0.5f; delay(60_000) } }
        val health = state.babies.maxOfOrNull { it.health } ?: LinkHealth.WAITING
        val good = if (state.role == Role.BABY) state.micOk && state.listeners.isNotEmpty() else health == LinkHealth.OK
        BackHandler(onBack = wake)
        Box(Modifier.fillMaxSize().background(Color.Black).clickable(onClick = wake), contentAlignment = Alignment.Center) {
            Text(stringResource(if (good) R.string.health_ok else if (state.role == Role.BABY) R.string.baby_nobody else R.string.health_waiting),
                Modifier.offset((x * 160).dp, (y * 400).dp), color = if (good) Color(0xFF2E4A38) else Color(0xFF6B5320))
        }
    }

    companion object {
        const val ACTION_RESUME = "monster.hexe.schlummerfunk.RESUME"
        private const val RELEASES = "https://github.com/close2/schlummerfunk/releases/latest"

        private fun newerVersion(): String? = try {
            val c = URL("https://api.github.com/repos/close2/schlummerfunk/releases/latest").openConnection() as HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 5000
            val tag = if (c.responseCode != 200) null else c.inputStream.use { Json.parseToJsonElement(it.readBytes().decodeToString()) }
                .jsonObject["tag_name"]?.jsonPrimitive?.content?.removePrefix("v")
            fun parts(v: String) = v.split('.').map { it.toIntOrNull() ?: 0 }
            tag?.takeIf { t ->
                val a = parts(t)
                val b = parts(BuildConfig.VERSION_NAME)
                (0 until maxOf(a.size, b.size)).map { a.getOrElse(it) { 0 }.compareTo(b.getOrElse(it) { 0 }) }.firstOrNull { it != 0 } == 1
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
