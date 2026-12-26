package monster.hexe.schlummerfunk.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.Channel
import monster.hexe.schlummerfunk.common.Reach
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.protocol.Matrix
import monster.hexe.schlummerfunk.protocol.Telegram
import monster.hexe.schlummerfunk.protocol.WhatsApp
import monster.hexe.schlummerfunk.protocol.isPhoneNumber
import monster.hexe.schlummerfunk.protocol.isWebLink

/** Opens [link] here, or brings it to another phone. */
@Composable
internal fun LinkButtons(link: String, open: Int, otherPhone: Int) {
    val context = LocalContext.current
    var code by rememberSaveable { mutableStateOf(false) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ open(context, Intent(Intent.ACTION_VIEW, Uri.parse(link))) }) { Text(stringResource(open)) }
        TextButton({
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("schlummerfunk", link))
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show() // newer versions show it themselves
        }) { Text(stringResource(R.string.copy)) }
        TextButton({ open(context, Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), null)) }) { Text(stringResource(R.string.share)) }
        TextButton({ code = !code }) { Text(stringResource(R.string.show_qr)) }
    }
    if (code) {
        val image = remember(link) { qr(link).asImageBitmap() }
        Small(stringResource(otherPhone))
        Image(image, null, Modifier.fillMaxWidth(0.7f).aspectRatio(1f).clip(RoundedCornerShape(16.dp)), filterQuality = FilterQuality.None)
    }
}

@Composable
private fun Waiting(text: Int) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
    Small(stringResource(text))
}

/** All messengers in one card. One can be open at a time, the others only show whether they are set up. */
@Composable
internal fun Messengers(state: UiState, client: Client, save: (Reach) -> Unit) = Section(stringResource(R.string.messengers)) {
    val reach = state.settings.reach
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    Small(stringResource(R.string.messengers_text))
    @Composable fun entry(name: String, to: String?, setup: @Composable () -> Unit) {
        val isOpen = open == name
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { open = if (isOpen) null else name }, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name)
                Small(to ?: stringResource(R.string.messenger_off), if (to != null) Good else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Symbol(if (isOpen) R.drawable.ic_less else R.drawable.ic_more)
        }
        if (isOpen) setup()
    }
    entry("WhatsApp", reach.whatsappTo.takeIf { reach.whatsapp }) { WhatsAppSetup(state, client, save) }
    entry("Telegram", reach.telegramName.takeIf { reach.telegram }) { TelegramSetup(state, client, save) }
    entry("Signal", reach.contacts.filter { it.signal }.joinToString { it.name }.takeIf { reach.signal }) { SignalSetup(state, client, save) }
    entry("Matrix", reach.matrixTo.takeIf { reach.matrixRoom.isNotEmpty() }) { MatrixSetup(state, client, save) }
    entry("ntfy", stringResource(R.string.messenger_on).takeIf { reach.ntfyUrl.isNotEmpty() }) { NtfySetup(state, client, save) }
}

@Composable
private fun Block(content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), Arrangement.spacedBy(10.dp), content = content)

private fun isServiceUrl(text: String) = text.isEmpty() || isWebLink(text)

@Composable
private fun WhatsAppSetup(state: UiState, client: Client, save: (Reach) -> Unit) = Block {
    val context = LocalContext.current
    val reach = state.settings.reach
    fun now() = client.state.value.settings.reach
    val invalid = stringResource(R.string.invalid)
    Small(stringResource(R.string.whatsapp_text))
    Choice(listOf(false to "CallMeBot", true to "Meta"), reach.whatsappMeta) { save(now().copy(whatsappMeta = it)) }
    Small(stringResource(if (reach.whatsappMeta) R.string.whatsapp_meta else R.string.whatsapp_callmebot))
    FilledTonalButton({ open(context, Intent(Intent.ACTION_VIEW, Uri.parse(if (reach.whatsappMeta) WhatsApp.META_PAGE else WhatsApp.CALLMEBOT_PAGE))) }) {
        Text(stringResource(R.string.whatsapp_guide))
    }
    Field(stringResource(R.string.whatsapp_to), reach.whatsappTo, valid = { it.isEmpty() || WhatsApp.isNumber(it) }, error = stringResource(R.string.whatsapp_bad_number)) { save(now().copy(whatsappTo = it)) }
    if (reach.whatsappMeta) {
        Field(stringResource(R.string.whatsapp_from), reach.whatsappFrom, valid = { it.isEmpty() || WhatsApp.isId(it) }, error = invalid) { save(now().copy(whatsappFrom = it)) }
        Secret(stringResource(R.string.whatsapp_token), reach.whatsappToken) { save(now().copy(whatsappToken = it)) }
        Field(stringResource(R.string.whatsapp_template), reach.whatsappTemplate, valid = { it.isEmpty() || WhatsApp.isTemplate(it) }, error = invalid) { save(now().copy(whatsappTemplate = it)) }
    } else Field(stringResource(R.string.whatsapp_key), reach.whatsappKey, valid = { t -> t.all { it.isLetterOrDigit() } }, error = invalid) { save(now().copy(whatsappKey = it)) }
    if (reach.whatsapp) Test(Channel.WHATSAPP, R.string.reach_test, state, client)
}

/** Like [Field], but longer and hidden. */
@Composable
internal fun Secret(title: String, value: String, save: (String) -> Unit) {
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
    fun flush() {
        val trimmed = typed.trim()
        if (trimmed != lastSent) {
            lastSent = trimmed
            currentSave(trimmed)
        }
    }
    LaunchedEffect(typed) { delay(600); flush() }
    DisposableEffect(Unit) { onDispose { flush() } }
    OutlinedTextField(typed, { typed = it.take(1000) }, Modifier.fillMaxWidth(), label = { Text(title) }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
}

@Composable
private fun NtfySetup(state: UiState, client: Client, save: (Reach) -> Unit) = Block {
    val reach = state.settings.reach
    val scope = rememberCoroutineScope()
    Small(stringResource(R.string.ntfy_text))
    var made by remember { mutableIntStateOf(0) }
    key(made) { Field(stringResource(R.string.ntfy_url), reach.ntfyUrl, valid = ::isServiceUrl, error = stringResource(R.string.invalid)) { save(client.state.value.settings.reach.copy(ntfyUrl = it)) } }
    if (reach.ntfyUrl.isEmpty()) TextButton({
        scope.launch {
            val url = "https://ntfy.sh/schlummerfunk-" + Telegram.newCode()
            save(client.state.value.settings.reach.copy(ntfyUrl = url))
            client.state.first { it.settings.reach.ntfyUrl == url }
            made++
        }
    }) { Text(stringResource(R.string.ntfy_make)) } else LinkButtons(reach.ntfyUrl, R.string.ntfy_open, R.string.ntfy_qr)
    if (reach.ntfyUrl.isNotEmpty()) Test(Channel.NTFY, R.string.reach_test, state, client)
}

@Composable
private fun SignalSetup(state: UiState, client: Client, save: (Reach) -> Unit) = Block {
    val reach = state.settings.reach
    Small(stringResource(R.string.signal_text))
    Field(stringResource(R.string.signal_url), reach.signalUrl, valid = ::isServiceUrl, error = stringResource(R.string.invalid)) { save(client.state.value.settings.reach.copy(signalUrl = it)) }
    if (reach.signalUrl.isNotEmpty()) {
        Field(stringResource(R.string.signal_from), reach.signalFrom, valid = { it.isEmpty() || isPhoneNumber(it) }, error = stringResource(R.string.invalid)) { save(client.state.value.settings.reach.copy(signalFrom = it)) }
        if (reach.contacts.any { it.signal }) Test(Channel.SIGNAL, R.string.reach_test, state, client) else Small(stringResource(R.string.signal_people), Warn)
    }
}

@Composable
private fun TelegramSetup(state: UiState, client: Client, save: (Reach) -> Unit) = Block {
    val context = LocalContext.current
    val reach = state.settings.reach
    val token = reach.telegramToken
    var changing by rememberSaveable { mutableStateOf(false) }
    if (reach.telegramChat.isNotEmpty() && !changing) {
        Text(stringResource(R.string.telegram_to, reach.telegramName))
        Test(Channel.TELEGRAM, R.string.reach_test, state, client)
        TextButton({ changing = true }) { Text(stringResource(R.string.change)) }
        return@Block
    }
    Small(stringResource(R.string.telegram_text))
    if (token.isEmpty()) {
        Text(stringResource(R.string.telegram_make))
        FilledTonalButton({ open(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/BotFather"))) }) { Text(stringResource(R.string.telegram_open_father)) }
        Text(stringResource(R.string.telegram_paste))
    }
    Field(stringResource(R.string.telegram_token), token, valid = { it.isEmpty() || Telegram.isToken(it) }, error = stringResource(R.string.invalid)) {
        save(client.state.value.settings.reach.copy(telegramToken = it, telegramChat = "", telegramName = ""))
    }
    if (token.isEmpty()) return@Block

    var bot by remember(token) { mutableStateOf<String?>(null) }
    var offline by remember(token) { mutableStateOf(false) }
    var chats by remember(token) { mutableStateOf(emptyList<Telegram.Chat>()) }
    fun use(chat: Telegram.Chat) {
        changing = false
        save(client.state.value.settings.reach.copy(telegramChat = chat.id, telegramName = chat.name))
    }
    // Goes on while Telegram is in front, so that everything is ready when the user returns.
    LaunchedEffect(token) {
        while (bot.isNullOrEmpty()) {
            bot = withContext(Dispatchers.IO) { Telegram.bot(token) }
            offline = bot == null
            if (bot == "") return@LaunchedEffect
            if (offline) delay(5000)
        }
        while (true) {
            val found = withContext(Dispatchers.IO) { Telegram.chats(token) }
            offline = found == null
            if (found != null) chats = found
            found?.firstOrNull { it.mine }?.let { if (it.id != client.state.value.settings.reach.telegramChat) return@LaunchedEffect use(it) }
            delay(3000)
        }
    }
    when (val name = bot) {
        null -> { }
        "" -> return@Block Small(stringResource(R.string.telegram_bad), Bad)
        else -> {
            Text(stringResource(R.string.telegram_start))
            SelectionContainer { Text("@$name", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium) }
            LinkButtons(Telegram.link(name), R.string.telegram_open_bot, R.string.telegram_qr)
            if (!offline) Waiting(R.string.telegram_waiting)
        }
    }
    if (offline) Small(stringResource(R.string.telegram_offline), Warn)
    if (chats.isNotEmpty()) {
        Small(stringResource(R.string.telegram_choose))
        Choice(chats.map { it.id to it.name }, reach.telegramChat) { id -> chats.find { it.id == id }?.let(::use) }
    }
    if (changing && reach.telegramChat.isNotEmpty()) TextButton({ changing = false }) { Text(stringResource(R.string.cancel)) }
}

@Composable
private fun MatrixSetup(state: UiState, client: Client, save: (Reach) -> Unit) = Block {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reach = state.settings.reach
    if (reach.matrixRoom.isNotEmpty()) {
        var joined by remember(reach.matrixRoom) { mutableStateOf<Boolean?>(null) }
        LaunchedEffect(reach.matrixRoom) {
            while (joined != true) {
                joined = withContext(Dispatchers.IO) { Matrix.joined(reach.matrixUrl, reach.matrixToken, reach.matrixRoom, reach.matrixTo) }
                delay(4000)
            }
        }
        Text(stringResource(R.string.telegram_to, reach.matrixTo))
        if (joined == false) {
            Waiting(R.string.matrix_waiting)
            LinkButtons(Matrix.roomLink(reach.matrixRoom), R.string.matrix_open, R.string.matrix_qr)
        }
        Test(Channel.MATRIX, R.string.reach_test, state, client)
        TextButton({
            save(client.state.value.settings.reach.copy(matrixUrl = "", matrixToken = "", matrixRoom = "", matrixTo = "", matrixLogin = false))
            if (reach.matrixLogin) kotlin.concurrent.thread { Matrix.logout(reach.matrixUrl, reach.matrixToken) }
        }) { Text(stringResource(R.string.disconnect)) }
        return@Block
    }
    var bot by rememberSaveable { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var to by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }
    Small(stringResource(R.string.matrix_text))
    TextButton({ open(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://app.element.io/#/register"))) }) { Text(stringResource(R.string.matrix_make)) }
    Account(bot, R.string.matrix_bot) { bot = it }
    OutlinedTextField(secret, { secret = it.take(1000) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.matrix_secret)) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
    Account(to, R.string.matrix_to) { to = it }
    val same = bot.trim().equals(to.trim(), true) && bot.isNotBlank()
    (if (same) R.string.matrix_same else problem)?.let { Small(stringResource(it), Bad) }
    if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
    else FilledTonalButton({
        busy = true
        problem = null
        scope.launch {
            try {
                val a = withContext(Dispatchers.IO) { Matrix.connect(bot.trim(), secret, to.trim()) }
                save(client.state.value.settings.reach.copy(matrixUrl = a.url, matrixToken = a.token, matrixRoom = a.room, matrixTo = to.trim(), matrixLogin = a.ownLogin))
                secret = ""
            } catch (e: Matrix.Failed) {
                problem = when (e.problem) {
                    Matrix.Problem.SERVER -> R.string.matrix_server
                    Matrix.Problem.LOGIN -> R.string.matrix_login
                    Matrix.Problem.BUSY -> R.string.matrix_busy
                    Matrix.Problem.INVITE -> R.string.matrix_invite
                }
            } finally { busy = false }
        }
    }, enabled = Matrix.isId(bot.trim()) && Matrix.isId(to.trim()) && secret.isNotEmpty() && !same) { Text(stringResource(R.string.matrix_connect)) }
}

@Composable
private fun Account(value: String, title: Int, change: (String) -> Unit) {
    val bad = value.isNotBlank() && !Matrix.isId(value.trim())
    OutlinedTextField(value, { change(it.take(260)) }, Modifier.fillMaxWidth(), label = { Text(stringResource(title)) }, singleLine = true, isError = bad,
        supportingText = if (bad) { { Text(stringResource(R.string.matrix_id_bad)) } } else null)
}
