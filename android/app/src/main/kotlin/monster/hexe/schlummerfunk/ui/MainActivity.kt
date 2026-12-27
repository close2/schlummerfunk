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
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import monster.hexe.schlummerfunk.BuildConfig
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.PairInfo
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.monitor.MonitorService
import monster.hexe.schlummerfunk.monitor.readPower
import monster.hexe.schlummerfunk.protocol.AlarmReason
import monster.hexe.schlummerfunk.protocol.Http
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.Role

private enum class Screen { HOME, PAIR, SETTINGS, CHECK, LOG, REACH, WATCH }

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
        if (visible) client.send(Command.Visible(true)) // the camera may be allowed now
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        client = Client(applicationContext)
        client.bind()
        if (savedInstanceState == null) onNewIntent(intent)
        setContent { AppTheme { Surface(Modifier.fillMaxSize().nightSky(), color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground) { Content() } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.component?.className == RESUME) resumeAsked = true
    }

    override fun onResume() {
        super.onResume()
        client.send(Command.Opened)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        client.send(Command.Visible(true))
    }

    override fun onStop() {
        super.onStop()
        visible = false
        client.send(Command.Visible(false))
        // Nobody is watching any more: spare camera, battery and data.
        if (!isChangingConfigurations && !AlarmActivity.visible) client.state.value.pairs.filter { it.want.video }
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
            // Both belong together for the user: calling, and ending a call that a mailbox has taken.
            permissions.launch(if (p == Manifest.permission.CALL_PHONE) arrayOf(p, Manifest.permission.ANSWER_PHONE_CALLS) else arrayOf(p))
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
        val lit = state.running && state.role == Role.BABY && state.light > 0
        val night = state.running && state.settings.nightScreen && charging || lit
        LaunchedEffect(lit) { if (lit) dark = true }
        LaunchedEffect(night, lastTouch, screen) {
            if (night && screen == Screen.HOME && state.babies.none { it.videoOn && state.pairs.any { p -> p.id == it.id && p.want.video } }) {
                delay(30_000)
                dark = true
            }
        }
        LaunchedEffect(state.running, state.ringing) { 
            // After a crash the baby phone stays dark until somebody touches it.
            if (state.ringing && !brightens(state) || !state.running && state.loaded && state.role != Role.BABY) dark = false
         }
        DisposableEffect(night, dark) {
            if (night || dark) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose { }
        }
        LaunchedEffect(dark) { if (!dark) brightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) } // otherwise the night screen decides
        if (dark) return NightScreen(state) { dark = false }

        BackHandler(screen != Screen.HOME) {
            if (screen == Screen.PAIR || screen == Screen.WATCH) client.send(Command.EndPairing)
            screen = Screen.HOME
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 640.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!state.loaded) return@Column CircularProgressIndicator()
                if (screen != Screen.HOME) Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ if (screen == Screen.PAIR || screen == Screen.WATCH) client.send(Command.EndPairing); screen = Screen.HOME }) {
                        Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back))
                    }
                    Text(stringResource(when (screen) {
                        Screen.PAIR -> if (state.role == Role.BABY) R.string.pair_add_parent else R.string.pair_add_baby
                        Screen.WATCH -> R.string.watch_add
                        Screen.SETTINGS -> R.string.settings
                        Screen.CHECK -> R.string.check
                        Screen.REACH -> R.string.reach
                        else -> R.string.log
                    }), style = MaterialTheme.typography.titleLarge)
                }
                when (screen) {
                    Screen.HOME -> if (state.role == null) Welcome() else Home(state, { screen = it }) { dark = true }
                    Screen.PAIR -> PairScreen(state, client) { client.send(Command.EndPairing); screen = Screen.HOME }
                    Screen.WATCH -> WatchScreen(state, client) { client.send(Command.EndPairing); screen = Screen.HOME }
                    Screen.SETTINGS -> SettingsScreen(state, client, ::requestPermission) { screen = Screen.REACH }
                    Screen.REACH -> ReachScreen(state, client, ::requestPermission)
                    Screen.CHECK -> CheckScreen(state, client, ::requestPermission)
                    Screen.LOG -> LogScreen(client)
                }
            }
        }
    }

    private fun brightness(value: Float) { window.attributes = window.attributes.apply { screenBrightness = value } }

    @Composable
    private fun Welcome() {
        Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
            Symbol(R.drawable.ic_status, MaterialTheme.colorScheme.primary, 88.dp)
            Text("schlummerfunk", style = MaterialTheme.typography.headlineLarge)
            Text(stringResource(R.string.welcome), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for ((role, icon, texts) in listOf(Triple(Role.BABY, R.drawable.ic_mic, R.string.role_baby to R.string.role_baby_text),
            Triple(Role.PARENT, R.drawable.ic_headphones, R.string.role_parent to R.string.role_parent_text)))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                .clickable { client.send(Command.SetRole(role)) }.padding(24.dp), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) {
                Symbol(icon, MaterialTheme.colorScheme.primary, 40.dp)
                Column {
                    Text(stringResource(texts.first), style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(texts.second), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        Small(stringResource(R.string.not_medical))
    }

    @Composable
    private fun Home(state: UiState, go: (Screen) -> Unit, darken: () -> Unit) {
        var stopping by remember { mutableStateOf(false) }
        var editing by rememberSaveable { mutableStateOf(false) }
        val baby = state.role == Role.BABY
        val pairs = state.pairs.filter { it.role == state.role }
        val phones = pairs.filter { !it.viewer }
        RoleSwitch(state)
        if (state.running) {
            if (baby) BabyPhoneView(state) else ParentPhoneView(state, client) {
                granted(Manifest.permission.RECORD_AUDIO).also { if (!it) requestPermission(Manifest.permission.RECORD_AUDIO) }
            }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
                OutlinedButton(darken, Modifier.weight(1f).heightIn(min = 52.dp)) { Labelled(R.drawable.ic_status, stringResource(R.string.dark)) }
                OutlinedButton({ stopping = true }, Modifier.weight(1f).heightIn(min = 52.dp)) { Labelled(R.drawable.ic_stop, stringResource(R.string.stop)) }
            }
        } else {
            if (state.settings.checkUpdates) UpdateHint()
            // Settings change outside of the app.
            val round by produceState(0) { while (true) { delay(1000); value++ } }
            val problems = remember(round, state) { checks(this, state) }.filter { !it.ok && it.title != R.string.check_connection }
            if (pairs.isNotEmpty() || baby && state.settings.reach.ready) Button({ if (problems.any { it.required && it.permission == null }) go(Screen.CHECK) else start(true) },
                Modifier.fillMaxWidth().padding(vertical = 8.dp).heightIn(min = 88.dp), shape = RoundedCornerShape(32.dp)) { Text(stringResource(R.string.start), style = MaterialTheme.typography.headlineSmall) }
            if (problems.isNotEmpty()) Section { problems.forEach { CheckRow(it, ::requestPermission) } }
        }
        if (phones.isEmpty()) Text(stringResource(if (baby) R.string.first_baby else R.string.first_parent), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (baby) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surfaceContainer).clickable { editing = true }.padding(16.dp),
            Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            Avatar(state.settings.babySymbol, state.settings.babyPhoto, 56.dp)
            Column {
                Text(state.settings.babyName.ifEmpty { stringResource(R.string.baby_profile) }, style = MaterialTheme.typography.titleMedium)
                Small(stringResource(R.string.baby_profile_text))
            }
        }
        if (editing) ProfileDialog(state.settings.babyName, state.settings.babySymbol, state.settings.babyPhoto, { editing = false }) { n, s, p ->
            client.send(Command.SetProfile(null, n, s, p))
        }
        Section(stringResource(R.string.pairs)) {
            pairs.forEach { PairRow(it) }
            val text = stringResource(if (baby) R.string.pair_add_parent else R.string.pair_add_baby)
            if (phones.isEmpty()) Button({ go(Screen.PAIR) }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(text) }
            else TextButton({ go(Screen.PAIR) }) { Text(text) }
            if (baby && phones.isNotEmpty() && state.settings.server.isNotEmpty()) TextButton({ go(Screen.WATCH) }) { Text(stringResource(R.string.watch_add)) }
        }
        Section(stringResource(R.string.reach)) {
            val reach = state.settings.reach
            Small(if (reach.ready) (reach.contacts.map { it.name } + listOfNotNull(reach.telegramName.ifEmpty { null }, "ntfy".takeIf { reach.ntfyUrl.isNotEmpty() })).joinToString()
                else stringResource(if (baby) R.string.reach_baby else R.string.reach_parent))
            TextButton({ go(Screen.REACH) }) { Text(stringResource(R.string.reach_open)) }
        }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
            for ((icon, text, target) in listOf(Triple(R.drawable.ic_good, R.string.check_short, Screen.CHECK), Triple(R.drawable.ic_history, R.string.log, Screen.LOG),
                Triple(R.drawable.ic_settings, R.string.settings, Screen.SETTINGS)))
                Column(Modifier.weight(1f).clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceContainer).clickable { go(target) }.padding(vertical = 14.dp, horizontal = 4.dp),
                    Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
                    Symbol(icon, MaterialTheme.colorScheme.secondary, 24.dp)
                    Text(stringResource(text), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
        }
        if (stopping) Confirm(stringResource(R.string.stop_question), stringResource(if (baby) R.string.stop_warning else R.string.stop_warning_parent),
            stringResource(R.string.stop), onNo = { stopping = false }) { stopping = false; client.send(Command.Stop) }
    }

    /** Says what this phone is and changes it. */
    @Composable
    private fun RoleSwitch(state: UiState) {
        var asking by remember { mutableStateOf<Role?>(null) }
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
            if (!state.running) Text(stringResource(R.string.welcome), style = MaterialTheme.typography.titleMedium, color = colors.secondary)
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(RoundedCornerShape(24.dp)).background(colors.surfaceContainer).padding(6.dp).selectableGroup(), Arrangement.spacedBy(6.dp)) {
                for ((role, icon, text) in listOf(Triple(Role.BABY, R.drawable.ic_mic, R.string.role_baby), Triple(Role.PARENT, R.drawable.ic_headphones, R.string.role_parent))) {
                    val on = state.role == role
                    val color = if (on) colors.onPrimary else colors.onSurfaceVariant
                    Column(Modifier.weight(1f).fillMaxHeight().heightIn(min = 72.dp).clip(RoundedCornerShape(18.dp)).background(if (on) colors.primary else Color.Transparent)
                        .selectable(on, role = androidx.compose.ui.semantics.Role.RadioButton) { if (!on) { if (state.running) asking = role else client.send(Command.SetRole(role)) } }
                        .padding(8.dp), Arrangement.spacedBy(4.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                        Symbol(icon, color, 26.dp)
                        Text(stringResource(text), color = color, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    }
                }
            }
            if (!state.running) Small(stringResource(if (state.role == Role.BABY) R.string.role_baby_text else R.string.role_parent_text))
        }
        asking?.let { role ->
            Confirm(stringResource(R.string.stop_question), stringResource(if (state.role == Role.BABY) R.string.stop_warning else R.string.stop_warning_parent),
                stringResource(R.string.change_role), onNo = { asking = null }) {
                asking = null
                client.send(Command.Stop)
                client.send(Command.SetRole(role))
            }
        }
    }

    @Composable
    private fun PairRow(pair: PairInfo) {
        var removing by remember { mutableStateOf(false) }
        var editing by rememberSaveable { mutableStateOf(false) }
        if (editing) ProfileDialog(pair.name, pair.symbol, pair.photo, { editing = false }) { n, s, p -> client.send(Command.SetProfile(pair.id, n, s, p)) }
        var renaming by remember { mutableStateOf<String?>(null) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            var menu by remember { mutableStateOf(false) }
            if (pair.role == Role.PARENT) Avatar(pair.symbol, pair.photo, 36.dp) else Symbol(if (pair.viewer) R.drawable.ic_video else R.drawable.ic_phone, MaterialTheme.colorScheme.onSurfaceVariant)
            Text(pair.name, Modifier.weight(1f).padding(start = 12.dp))
            Box {
                IconButton({ menu = true }) { Icon(painterResource(R.drawable.ic_menu), stringResource(R.string.more)) }
                DropdownMenu(menu, { menu = false }) {
                    if (pair.role == Role.PARENT) DropdownMenuItem({ Text(stringResource(R.string.baby_profile)) }, { menu = false; editing = true })
                    else DropdownMenuItem({ Text(stringResource(R.string.rename)) }, { menu = false; renaming = pair.name })
                    DropdownMenuItem({ Text(stringResource(R.string.remove)) }, { menu = false; removing = true })
                }
            }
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
        val good = if (state.role == Role.BABY) state.micOk && (state.listeners.any { !it.viewer } || state.alone) else health == LinkHealth.OK
        BackHandler(onBack = wake)
        // The night light of the baby phone, or the gentle light for the parents. Both come and go slowly.
        val baby = state.role == Role.BABY
        var heard by remember { mutableStateOf(false) }
        val noisy = !baby && state.settings.brighten && state.babies.any { it.noisy && it.pausedLatest == 0L }
        LaunchedEffect(noisy) { if (!noisy) delay(20_000); heard = noisy }
        val target = if (baby) state.light / 100f else if (heard) 1f else 0f
        val glow by animateFloatAsState(target, tween(if (baby) 4_000 else 20_000, easing = LinearEasing), label = "glow")
        LaunchedEffect(Unit) { snapshotFlow { (glow * 50).roundToInt() }.collect { brightness(DARK + it / 50f * 0.3f) } }
        val lit = if (baby) Color(0xFFC01800) else Color(0xFF7A5522)
        val background = lerp(Color.Black, lit, (glow * 4).coerceAtMost(1f) * (0.4f + 0.6f * glow))
        Box(Modifier.fillMaxSize().background(background).clickable(onClick = wake), contentAlignment = Alignment.Center) {
            val color = if (glow > 0.03f) Color.Black else if (good && state.problems.isEmpty()) Color(0xFF3A5E47) else Color(0xFF8A6A28)
            Column(Modifier.offset((x * 120).dp, (y * 400).dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
                Symbol(if (good) R.drawable.ic_status else R.drawable.ic_warning, color, 44.dp)
                Text(stringResource(if (good) R.string.health_ok else if (state.role == Role.BABY) R.string.baby_nobody else R.string.health_waiting), color = color,
                    style = MaterialTheme.typography.titleLarge)
                if (good) state.babies.forEach { b ->
                    quietMinutes(b)?.let { Text((if (state.babies.size > 1) b.name + " · " else "") + stringResource(R.string.quiet_for) + " " + duration(it), color = color) }
                }
            }
        }
    }

    companion object {
        @Volatile var visible = false

        /** Another name of this activity that only this app can use. */
        const val RESUME = "monster.hexe.schlummerfunk.ui.ResumeActivity"
        private const val DARK = 0.01f

        /** Only a noisy baby: then the night screen itself is the signal. */
        private fun brightens(state: UiState) = state.settings.brighten && state.problems.all { it.reason == AlarmReason.NOISE }

        private const val RELEASES = "https://github.com/close2/schlummerfunk/releases/latest"

        private fun newerVersion(): String? = try {
            val body = Http.request("https://api.github.com/repos/close2/schlummerfunk/releases/latest")?.takeIf { it.first == 200 }?.second
            val tag = body?.let { Json.parseToJsonElement(it).jsonObject["tag_name"]?.jsonPrimitive?.contentOrNull?.removePrefix("v") }
            fun parts(v: String) = v.split('.').map { it.toIntOrNull() ?: 0 }
            tag?.takeIf { t ->
                val a = parts(t)
                val b = parts(BuildConfig.VERSION_NAME)
                (0 until maxOf(a.size, b.size)).map { a.getOrElse(it) { 0 }.compareTo(b.getOrElse(it) { 0 }) }.firstOrNull { it != 0 } == 1
            }
        } catch (_: RuntimeException) {
            null
        }
    }
}
